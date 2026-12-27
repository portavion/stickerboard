# /// script
# requires-python = ">=3.11"
# dependencies = ["pillow", "requests"]
# ///
"""Fetches real photos with a known subject for scripts/cutout/bench.sh: photos.py <folder> [count per set]

- VizWiz-SalientObject validation (CC BY 4.0): photos people took with their phones, a third each with a small,
  medium and large subject. Only the sampled files are read out of the 3.5 GB archive.
- COCO val2017 (Flickr, Creative Commons): pets, people, food and objects, filtered to one clear central subject.

Writes `name.jpg` with its original bytes, EXIF included, and `name.png`, the upright subject mask.
"""
import io
import json
import random
import sys
import zipfile
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests
from PIL import Image, ImageChops, ImageDraw

VIZWIZ_IMAGES = "https://vizwiz.cs.colorado.edu/VizWiz_final/images/val.zip"
VIZWIZ_MASKS = "https://vizwiz.org/wp-content/uploads/2023/01/VizWiz-SalientObject-Challenge.zip"
COCO_MASKS = "http://images.cocodataset.org/annotations/annotations_trainval2017.zip"
COCO_GROUPS = {"person", "animal", "food", "accessory", "vehicle"}
COCO_OBJECTS = {"teddy bear", "cup", "bottle", "potted plant", "vase", "chair", "clock", "umbrella"}


class RemoteFile(io.RawIOBase):
    def __init__(self, url):
        self.url, self.at = url, 0
        self.size = int(requests.head(url, timeout=30).headers["content-length"])

    def seekable(self):
        return True

    def readable(self):
        return True

    def tell(self):
        return self.at

    def seek(self, offset, whence=0):
        self.at = {0: 0, 1: self.at, 2: self.size}[whence] + offset
        return self.at

    def readinto(self, buffer):
        if self.at >= self.size or not len(buffer):
            return 0
        end = min(self.at + len(buffer), self.size) - 1
        r = requests.get(self.url, headers={"Range": f"bytes={self.at}-{end}"}, timeout=60)
        r.raise_for_status()
        buffer[:len(r.content)] = r.content
        self.at += len(r.content)
        return len(r.content)


def remote_zip(url):
    return zipfile.ZipFile(io.BufferedReader(RemoteFile(url), 1 << 18))


def mask(width, height, polygons, even_odd):
    """Long side 512. VizWiz draws holes as extra polygons; COCO polygons are parts of one object."""
    s = 512 / max(width, height)
    size = (round(width * s), round(height * s))
    total = Image.new("1", size)
    for points in polygons:
        part = Image.new("1", size)
        ImageDraw.Draw(part).polygon([(x * s, y * s) for x, y in points], fill=1)
        total = (ImageChops.logical_xor if even_odd else ImageChops.logical_or)(total, part)
    return total.convert("L")


def area(points):
    return abs(sum(x0 * y1 - x1 * y0 for (x0, y0), (x1, y1) in zip(points, points[1:] + points[:1]))) / 2


def vizwiz(out, count):
    with remote_zip(VIZWIZ_MASKS) as z:
        labels = json.loads(z.read("VizWiz-SalientObject-Challenge/VizWiz_SOD_val_challenge.json"))
    by_size = defaultdict(list)
    for name, a in sorted(labels.items()):
        if a["Full Screen"] or not a["Salient Object"]:
            continue
        height, width = a["Ground Truth Dimensions"]
        share = sum(map(area, a["Salient Object"])) / (width * height)
        if 0.02 <= share <= 0.85:
            by_size["small" if share < 0.15 else "medium" if share < 0.4 else "large"].append(name)
    rng = random.Random(20261222)
    each, extra = divmod(count, len(by_size))
    names = [n for i, group in enumerate(by_size.values()) for n in rng.sample(group, each + (i < extra))]

    def fetch(chunk):
        with remote_zip(VIZWIZ_IMAGES) as z:
            paths = {Path(p).name: p for p in z.namelist()}
            for name in chunk:
                (out / f"v_{Path(name).stem}.jpg").write_bytes(z.read(paths[name]))

    with ThreadPoolExecutor(8) as pool:
        list(pool.map(fetch, [names[i::8] for i in range(min(8, len(names)))]))
    for name in names:
        height, width = labels[name]["Ground Truth Dimensions"]
        mask(width, height, labels[name]["Salient Object"], even_odd=True).save(out / f"v_{Path(name).stem}.png")


def coco(out, count):
    with remote_zip(COCO_MASKS) as z:
        data = json.loads(z.read("annotations/instances_val2017.json"))
    images = {i["id"]: i for i in data["images"]}
    categories = {c["id"]: c for c in data["categories"]}
    objects = defaultdict(list)
    for a in data["annotations"]:
        objects[a["image_id"]].append(a)
    clear = []
    for image_id, found in sorted(objects.items()):
        image = images[image_id]
        size = image["width"] * image["height"]
        subject, *others = sorted(found, key=lambda a: -a["area"])
        category = categories[subject["category_id"]]
        x, y, w, h = subject["bbox"]
        share = subject["area"] / size
        if (
            not subject["iscrowd"]
            and (category["supercategory"] in COCO_GROUPS or category["name"] in COCO_OBJECTS)
            and 0.05 < share < 0.6
            and sum(a["area"] for a in others) / size <= 0.1 * share
            and abs((x + w / 2) / image["width"] - 0.5) <= 0.25
            and abs((y + h / 2) / image["height"] - 0.5) <= 0.25
        ):
            clear.append((image, subject))

    def fetch(pair):
        image, subject = pair
        stem = f"c_{Path(image['file_name']).stem}"
        photo = requests.get(image["coco_url"], timeout=60)
        photo.raise_for_status()
        (out / f"{stem}.jpg").write_bytes(photo.content)
        polygons = [list(zip(p[::2], p[1::2])) for p in subject["segmentation"]]
        mask(image["width"], image["height"], polygons, even_odd=False).save(out / f"{stem}.png")

    with ThreadPoolExecutor(8) as pool:
        list(pool.map(fetch, random.Random(3).sample(clear, min(count, len(clear)))))


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    per_set = int(sys.argv[2]) if len(sys.argv) > 2 else 48
    folder.mkdir(parents=True, exist_ok=True)
    vizwiz(folder, per_set)
    coco(folder, per_set)
    print(len(list(folder.glob("*.jpg"))), "photos in", folder)
