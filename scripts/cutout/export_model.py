# /// script
# requires-python = "==3.12.*"
# dependencies = ["torch==2.16.0", "torchvision==0.29.2", "transformers==5.27.1", "timm==1.0.32", "einops", "kornia", "litert-torch==0.12.0", "litert-quantizer==0.13.0", "ai-edge-litert==2.5.0", "huggingface-hub"]
# ///
"""Builds app/src/main/assets/birefnet_lite_768_wi8.tflite from the MIT BiRefNet_lite weights.

    uv run scripts/cutout/export_model.py app/src/main/assets/birefnet_lite_768_wi8.tflite

The graph takes RGB in [0, 1] as 1x768x768x3 and returns the subject probability as 1x768x768x1. A direct export
needs 1.7 GB and takes three times as long, so the decoder is rewritten first. Two rewrites are not
exact: deformable convolution offsets are rounded to whole pixels, and folding ipt_blk1 changes the outermost pixels
of the frame. Neither moved the benchmark score.
"""
import sys
import tempfile
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from huggingface_hub import snapshot_download
from transformers import AutoModelForImageSegmentation

SIZE = 768
REVISION = "2ae66b9b0d60c56f52edeb37328a1fa5e425bfcc"


def fold_bn(weight, bn):
    gain = bn.weight / torch.sqrt(bn.running_var + bn.eps)
    return weight * gain.view(-1, *[1] * (weight.dim() - 1)), bn.bias - bn.running_mean * gain


def conv(weight, bias=None, padding=0):
    out, into, k, _ = weight.shape
    c = nn.Conv2d(into, out, k, padding=padding, bias=bias is not None)
    c.weight.copy_(weight)
    if bias is not None:
        c.bias.copy_(bias)
    return c


class Deform(nn.Module):
    """deform_conv2d as channel-last GATHER and FULLY_CONNECTED, up to nine kernel points at a time."""

    def __init__(self, d, weight, bias):
        super().__init__()
        k = weight.shape[-1]
        self.points = points = k * k
        self.step = 7 if k == 7 else points
        dy_then_dx = torch.cat([torch.arange(0, 2 * points, 2), torch.arange(1, 2 * points, 2)])
        rows = [i // k - d.padding for i in range(points)]
        cols = [i % k - d.padding for i in range(points)]
        # +1 skips the zero border added in forward; +0.5 turns floor into round.
        base = torch.tensor(rows + cols, dtype=torch.float32) + 1.5
        o, m = d.offset_conv, d.modulator_conv
        self.control = conv(
            torch.cat([o.weight[dy_then_dx], m.weight]),
            torch.cat([o.bias[dy_then_dx] + base, m.bias]),
            padding=d.padding,
        )
        per_point = weight.permute(2, 3, 1, 0).reshape(points, weight.shape[1], weight.shape[0])
        self.mix = nn.ModuleList()
        for i in range(0, points, self.step):
            w = per_point[i:i + self.step].reshape(-1, weight.shape[0])
            layer = nn.Linear(w.shape[0], w.shape[1], bias=i == 0)
            layer.weight.copy_(w.T)
            if i == 0:
                layer.bias.copy_(bias)
            self.mix.append(layer)

    def forward(self, x, after):
        _, c, h, w = x.shape
        n = self.points
        stride, last = w + 2, (h + 2) * (w + 2) - 1
        control = self.control(x).permute(0, 2, 3, 1).reshape(h * w, 3 * n)
        table = F.pad(x, (1, 1, 1, 1)).permute(0, 2, 3, 1).reshape((h + 2) * stride, c)
        gy = torch.arange(h, dtype=torch.float32).view(h, 1).expand(h, w).reshape(h * w, 1)
        gx = torch.arange(w, dtype=torch.float32).view(1, w).expand(h, w).reshape(h * w, 1)
        row = torch.floor(torch.clamp(control[:, :n] + gy, 0, h + 1))
        col = torch.floor(torch.clamp(control[:, n:2 * n] + gx, 0, w + 1))
        index = (row * stride + col).to(torch.int32)
        gain = 2 * torch.sigmoid(control[:, 2 * n:])
        y = 0
        for layer, i in zip(self.mix, range(0, n, self.step)):
            k = min(self.step, n - i)
            at = index[:, i:i + k].reshape(-1)
            # LiteRT runs every GATHER whose inputs are ready before the next XNNPACK block, which would keep all
            # chunks in memory at once. This bound never changes the index; it only makes it wait for `after`.
            at = torch.minimum(at, last + torch.clamp(torch.abs(after.reshape(-1)[:1]), 0, 1).to(torch.int32))
            sampled = torch.index_select(table, 0, at).reshape(h * w, k, c) * gain[:, i:i + k].reshape(h * w, k, 1)
            y = after = y + layer(sampled.reshape(h * w, k * c))
        return y.reshape(1, h, w, -1).permute(0, 3, 1, 2)


class Aspp(nn.Module):
    """ASPPDeformable with batch norms folded and the 1x1 fuse split per branch, so the branches are never concatenated."""

    def __init__(self, a):
        super().__init__()
        n = a.in_channelster
        fuse, bias = fold_bn(a.conv1.weight, a.bn1)
        self.pool = conv(*fold_bn(a.global_avg_pool[1].weight, a.global_avg_pool[2]))
        self.branches = nn.ModuleList(
            Deform(b.atrous_conv, *fold_bn(b.atrous_conv.regular_conv.weight, b.bn)) for b in [a.aspp1, *a.aspp_deforms]
        )
        self.fuse = nn.ModuleList(
            conv(fuse[:, i * n:(i + 1) * n], bias if i == 0 else None) for i in range(len(self.branches))
        )
        self.fuse_pool = conv(fuse[:, len(self.branches) * n:])

    def forward(self, x):
        y = self.fuse_pool(F.relu(self.pool(x.mean((2, 3), keepdim=True))))
        for branch, fuse in zip(self.branches, self.fuse):
            y = y + fuse(F.relu(branch(x, y)))
        return F.relu(y)


class LastBlock(nn.Module):
    """decoder_block1, keeping its output for [Net] and handing the original decoder one channel to discard."""

    def __init__(self, block):
        super().__init__()
        self.block = block
        self.out = None

    def forward(self, x):
        self.out = self.block(x)
        return self.out[:, :1]


class Net(nn.Module):
    """BiRefNet whose output layer projects to one channel before the upsample to full size instead of after it."""

    def __init__(self, model):
        super().__init__()
        self.register_buffer("mean", torch.tensor([0.485, 0.456, 0.406]).view(1, 3, 1, 1))
        self.register_buffer("std", torch.tensor([0.229, 0.224, 0.225]).view(1, 3, 1, 1))
        replace_aspp(model)
        d = model.decoder
        weight, bias = d.conv_out1[0].weight, d.conv_out1[0].bias
        first, second = d.ipt_blk1.conv1, d.ipt_blk1.conv_out
        split = weight.shape[1] - second.out_channels
        self.features = conv(weight[:, :split], bias)
        # ipt_blk1 is two 3x3 convs with nothing between them, followed by the linear 1x1: one 5x5 conv.
        w2 = torch.einsum("on,ncij->ocij", weight[:, split:, 0, 0], second.weight)
        w = F.conv_transpose2d(w2.flip(2, 3), first.weight.flip(2, 3)).flip(2, 3)
        self.pixels = conv(w, weight[:, split:, 0, 0] @ second.bias + w2.sum((2, 3)) @ first.bias, padding=2)
        d.decoder_block1 = LastBlock(d.decoder_block1)
        d.ipt_blk1 = d.conv_out1 = nn.Identity()
        self.model = model

    def forward(self, x):
        x = (x.permute(0, 3, 1, 2) - self.mean) / self.std
        self.model(x)
        coarse = self.features(self.model.decoder.decoder_block1.out)
        y = F.interpolate(coarse, size=x.shape[2:], mode="bilinear", align_corners=True) + self.pixels(x)
        return torch.sigmoid(y).permute(0, 2, 3, 1)


def replace_aspp(module):
    for name, child in list(module.named_children()):
        if type(child).__name__ == "ASPPDeformable":
            setattr(module, name, Aspp(child))
        else:
            replace_aspp(child)


def load():
    path = snapshot_download("ZhengPeng7/BiRefNet_lite", revision=REVISION)
    return AutoModelForImageSegmentation.from_pretrained(path, trust_remote_code=True).float().eval()


def main():
    import litert_torch
    from ai_edge_litert.interpreter import Interpreter
    from litert_quantizer import quantizer, recipe

    torch.set_grad_enabled(False)
    net = Net(load()).eval()
    out = Path(sys.argv[1])
    with tempfile.TemporaryDirectory() as tmp:
        float_model = f"{tmp}/fp32.tflite"
        litert_torch.convert(net, (torch.zeros(1, SIZE, SIZE, 3),)).export(float_model)
        q = quantizer.Quantizer(float_model)
        q.load_quantization_recipe(recipe.dynamic_wi8_afp32())
        q.quantize().export_model(str(out), overwrite=True)

    # A bright disc on a dark gradient: the original network and the shipped file must agree on it.
    yy, xx = np.mgrid[0:SIZE, 0:SIZE] / SIZE
    photo = np.stack([0.2 + 0.2 * xx, 0.2 + 0.1 * yy, np.full_like(xx, 0.3)], -1)
    photo[(yy - 0.5) ** 2 + (xx - 0.45) ** 2 < 0.06] = (0.9, 0.5, 0.2)
    photo = photo.astype(np.float32)[None]
    x = (torch.from_numpy(photo).permute(0, 3, 1, 2) - net.mean) / net.std
    expected = torch.sigmoid(load()(x)[-1])[0, 0].numpy()
    interpreter = Interpreter(str(out), num_threads=4)
    interpreter.allocate_tensors()
    interpreter.set_tensor(interpreter.get_input_details()[0]["index"], photo)
    interpreter.invoke()
    got = interpreter.get_tensor(interpreter.get_output_details()[0]["index"])[0, ..., 0]
    disagree = float(((got > 0.5) != (expected > 0.5)).mean())
    print(f"{out} {out.stat().st_size / 1e6:.1f} MB, subject {expected.mean():.1%} of the frame, {disagree:.3%} of pixels disagree")
    assert 0.1 < expected.mean() < 0.3 and disagree < 0.01


if __name__ == "__main__":
    main()
