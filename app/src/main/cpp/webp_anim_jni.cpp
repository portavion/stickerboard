#include <android/log.h>
#include <jni.h>
#include <webp/encode.h>
#include <webp/mux.h>

#include <cstdint>

namespace {

constexpr const char* kTag = "stickerboard-webp";
constexpr uint32_t kAlphaCutoff = 5;

void pruneFaintAlpha(WebPPicture& pic) {
    if (!pic.argb) return;
    for (int y = 0; y < pic.height; ++y) {
        uint32_t* row = pic.argb + y * pic.argb_stride;
        for (int x = 0; x < pic.width; ++x) {
            if ((row[x] >> 24) <= kAlphaCutoff) {
                row[x] = 0;
            }
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_portavion_stickerboard_NativeWebpAnim_nativeEncodeRgbaFrames(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray frames,
    jint width,
    jint height,
    jint frameDurationMs,
    jfloat quality,
    jint alphaQuality,
    jboolean minimizeSize,
    jboolean allowMixed,
    jboolean useSharpYuv,
    jint method) {
    if (!frames || width <= 0 || height <= 0 || frameDurationMs <= 0) {
        return nullptr;
    }
    const jsize frameCount = env->GetArrayLength(frames);
    if (frameCount <= 0) {
        return nullptr;
    }

    WebPAnimEncoderOptions animOpts;
    if (!WebPAnimEncoderOptionsInit(&animOpts)) {
        return nullptr;
    }
    animOpts.anim_params.bgcolor = 0;
    animOpts.anim_params.loop_count = 0;
    animOpts.minimize_size = minimizeSize ? 1 : 0;
    animOpts.allow_mixed = allowMixed ? 1 : 0;
    if (!minimizeSize) {
        animOpts.kmin = 9;
        animOpts.kmax = 17;
    }

    WebPConfig config;
    if (!WebPConfigInit(&config)) {
        return nullptr;
    }
    config.lossless = 0;
    config.quality = quality;
    config.alpha_quality = alphaQuality;
    config.alpha_filtering = 1;
    config.alpha_compression = 1;
    config.method = method;
    config.use_sharp_yuv = useSharpYuv ? 1 : 0;
    config.exact = 0;
    config.thread_level = 1;
    if (!WebPValidateConfig(&config)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid WebPConfig");
        return nullptr;
    }

    WebPAnimEncoder* enc = WebPAnimEncoderNew(width, height, &animOpts);
    if (!enc) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "WebPAnimEncoderNew failed");
        return nullptr;
    }

    const jsize expectedBytes = width * height * 4;
    bool ok = true;
    for (jsize i = 0; i < frameCount; ++i) {
        auto frameObj = static_cast<jbyteArray>(env->GetObjectArrayElement(frames, i));
        if (!frameObj || env->GetArrayLength(frameObj) != expectedBytes) {
            if (frameObj) env->DeleteLocalRef(frameObj);
            ok = false;
            break;
        }
        jbyte* rgba = env->GetByteArrayElements(frameObj, nullptr);
        if (!rgba) {
            env->DeleteLocalRef(frameObj);
            ok = false;
            break;
        }

        WebPPicture pic;
        if (!WebPPictureInit(&pic)) {
            env->ReleaseByteArrayElements(frameObj, rgba, JNI_ABORT);
            env->DeleteLocalRef(frameObj);
            ok = false;
            break;
        }
        pic.width = width;
        pic.height = height;
        pic.use_argb = 1;

        const int imported = WebPPictureImportRGBA(
            &pic,
            reinterpret_cast<const uint8_t*>(rgba),
            width * 4);
        env->ReleaseByteArrayElements(frameObj, rgba, JNI_ABORT);
        env->DeleteLocalRef(frameObj);

        if (!imported) {
            WebPPictureFree(&pic);
            ok = false;
            break;
        }

        pruneFaintAlpha(pic);
        const int added = WebPAnimEncoderAdd(enc, &pic, i * frameDurationMs, &config);
        WebPPictureFree(&pic);
        if (!added) {
            __android_log_print(
                ANDROID_LOG_ERROR,
                kTag,
                "WebPAnimEncoderAdd failed on frame %d: %s",
                i,
                WebPAnimEncoderGetError(enc));
            ok = false;
            break;
        }
    }

    if (ok && !WebPAnimEncoderAdd(enc, nullptr, frameCount * frameDurationMs, nullptr)) {
        ok = false;
    }

    WebPData webpData;
    WebPDataInit(&webpData);
    jbyteArray result = nullptr;
    if (ok && WebPAnimEncoderAssemble(enc, &webpData) && webpData.bytes && webpData.size > 0) {
        result = env->NewByteArray(static_cast<jsize>(webpData.size));
        if (result) {
            env->SetByteArrayRegion(
                result,
                0,
                static_cast<jsize>(webpData.size),
                reinterpret_cast<const jbyte*>(webpData.bytes));
        }
    } else if (ok) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "WebPAnimEncoderAssemble failed: %s",
            WebPAnimEncoderGetError(enc));
    }

    WebPDataClear(&webpData);
    WebPAnimEncoderDelete(enc);
    return result;
}
