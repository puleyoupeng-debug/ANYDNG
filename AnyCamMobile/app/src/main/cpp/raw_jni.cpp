#include <jni.h>
#include <android/log.h>
#include <mutex>
#include <memory>
#include <string>
#include <vector>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <cctype>
#include <cmath>
#include <new>

#include "libraw/libraw.h"

#define LOG_TAG "AnyCamJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" int dcraw_main(int argc, char* argv[]);

static std::mutex g_decode_mutex;

// ---------------------------------------------------------------------------
// Box-average downscale from an interleaved RGB16 buffer.
// Writes little-endian int16_t, the layout expected by JVM short[] on Android.
// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// Adaptive auto-exposure with highlight protection. Chooses the largest gain
// that still keeps the top 1% of pixels below a white anchor (so a bright sky
// is not pushed to pure white) while lifting the midtones toward a target.
// Operates on true linear data: LibRaw/dcraw auto-brighten is disabled upstream
// so the highlight headroom is intact when this runs.
// ---------------------------------------------------------------------------
static float computeAutoGain(const uint16_t* src, int w, int h) {
    const size_t npix = (size_t)w * h;
    if (npix == 0) return 1.0f;
    size_t step = npix / 400000;
    if (step < 1) step = 1;
    const int BINS = 4096;
    std::vector<uint32_t> hist(BINS, 0);
    size_t n = 0;
    for (size_t p = 0; p < npix; p += step) {
        const uint16_t* px = src + p * 3;
        uint32_t lum = ((uint32_t)px[0] + px[1] + px[2]) / 3;
        int b = (int)(lum >> 4);
        if (b >= BINS) b = BINS - 1;
        hist[b]++;
        n++;
    }
    if (n == 0) return 1.0f;

    auto percentile = [&](double q) -> float {
        size_t want = (size_t)(q * (double)n);
        if (want < 1) want = 1;
        size_t acc = 0;
        for (int b = 0; b < BINS; b++) {
            acc += hist[b];
            if (acc >= want) return ((float)b + 0.5f) * 16.0f / 65535.0f;
        }
        return 1.0f;
    };
    const float median = percentile(0.50);
    const float hi     = percentile(0.99);

    const float MID_TARGET   = 0.18f; // lift midtones toward this
    const float WHITE_ANCHOR = 0.96f; // never push the top 1% past this
    float gainMid = median > 1e-4f ? MID_TARGET / median : 4.0f;
    float gainHi  = hi     > 1e-4f ? WHITE_ANCHOR / hi   : 4.0f;
    float gain = gainMid < gainHi ? gainMid : gainHi; // protect highlights
    if (gain < 1.0f) gain = 1.0f;
    if (gain > 4.0f) gain = 4.0f;
    LOGI("auto exposure: median=%.3f p99=%.3f gain=%.3f (%.2f EV)",
         median, hi, gain, log2f(gain));
    return gain;
}

static void downscaleRgb16(
    const uint16_t* src, int srcW, int srcH,
    std::vector<int16_t>& dst, int dstW, int dstH,
    float gain
) {
    dst.resize((size_t)dstW * dstH * 3);
    for (int dy = 0; dy < dstH; dy++) {
        int sy0 = (int)((int64_t)dy * srcH / dstH);
        int sy1 = (int)((int64_t)(dy + 1) * srcH / dstH);
        if (sy1 <= sy0) sy1 = sy0 + 1;
        if (sy1 > srcH) sy1 = srcH;
        for (int dx = 0; dx < dstW; dx++) {
            int sx0 = (int)((int64_t)dx * srcW / dstW);
            int sx1 = (int)((int64_t)(dx + 1) * srcW / dstW);
            if (sx1 <= sx0) sx1 = sx0 + 1;
            if (sx1 > srcW) sx1 = srcW;
            uint64_t rSum = 0, gSum = 0, bSum = 0;
            uint32_t count = 0;
            for (int sy = sy0; sy < sy1; sy++) {
                const uint16_t* row = src + (size_t)sy * srcW * 3;
                for (int sx = sx0; sx < sx1; sx++) {
                    rSum += row[sx * 3 + 0];
                    gSum += row[sx * 3 + 1];
                    bSum += row[sx * 3 + 2];
                    count++;
                }
            }
            size_t idx = ((size_t)dy * dstW + dx) * 3;
            double vr = (double)rSum / count * gain;
            double vg = (double)gSum / count * gain;
            double vb = (double)bSum / count * gain;
            if (vr > 65535.0) vr = 65535.0;
            if (vg > 65535.0) vg = 65535.0;
            if (vb > 65535.0) vb = 65535.0;
            dst[idx + 0] = (int16_t)(uint16_t)(vr + 0.5);
            dst[idx + 1] = (int16_t)(uint16_t)(vg + 0.5);
            dst[idx + 2] = (int16_t)(uint16_t)(vb + 0.5);
        }
    }
}

// Decoded intermediate pixel cap (RGB16 ≈ 6 bytes/px): dcraw_make_mem_image
// cannot allocate more than this, so very large RAWs (100MP+ sensors,
// medium-format, pixel-shift) won't OOM native memory. When exceeded we
// decode at half resolution, cutting the allocation 4×.
static const int64_t MAX_DECODE_PIXELS = 50000000;  // 50 MP ≈ 300 MB
// "Original size" exports (maxDim == 0) are still capped to this edge length
// so a single full-res export cannot double-allocate a multi-GB buffer.
static const int SAFE_OUTPUT_MAX_DIM = 8192;

static void computeTarget(int srcW, int srcH, int maxDim, int* dstW, int* dstH) {
    *dstW = srcW;
    *dstH = srcH;
    if (maxDim > 0 && (srcW > maxDim || srcH > maxDim)) {
        float scale = (float)maxDim / (float)(srcW > srcH ? srcW : srcH);
        *dstW = (int)(srcW * scale);
        *dstH = (int)(srcH * scale);
        if (*dstW < 1) *dstW = 1;
        if (*dstH < 1) *dstH = 1;
    }
}

static jobject buildRawImage(
    JNIEnv* env, int w, int h, const std::vector<int16_t>& rgb16,
    const std::string& make, const std::string& model,
    const float* rgbCam
) {
    jshortArray jRgb = env->NewShortArray((jsize)rgb16.size());
    if (!jRgb) {
        LOGE("Failed to allocate ShortArray of size %zu", rgb16.size());
        return nullptr;
    }
    env->SetShortArrayRegion(jRgb, 0, (jsize)rgb16.size(), rgb16.data());

    jclass cls = env->FindClass("com/anycam/mobile/raw/RawImage");
    if (!cls) {
        LOGE("RawImage class not found");
        env->DeleteLocalRef(jRgb);
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>",
        "(II[SLjava/lang/String;Ljava/lang/String;[F)V");
    if (!ctor) {
        LOGE("RawImage constructor (II[SLjava/lang/String;Ljava/lang/String;[F)V not found");
        env->DeleteLocalRef(jRgb);
        return nullptr;
    }
    jstring jMake = env->NewStringUTF(make.c_str());
    jstring jModel = env->NewStringUTF(model.c_str());
    jfloatArray jCam = nullptr;
    if (rgbCam) {
        jCam = env->NewFloatArray(9);
        if (jCam) env->SetFloatArrayRegion(jCam, 0, 9, rgbCam);
    }
    jobject result = env->NewObject(cls, ctor, (jint)w, (jint)h, jRgb, jMake, jModel, jCam);
    env->DeleteLocalRef(jMake);
    env->DeleteLocalRef(jModel);
    if (jCam) env->DeleteLocalRef(jCam);
    env->DeleteLocalRef(jRgb);
    return result;
}

// LibRaw's own camera -> sRGB matrix (imgdata.color.rgb_cam, 3x4, row-major
// output channel x camera channel). This is the matrix LibRaw itself uses in
// dcraw_process, so it already accounts for the file's ColorMatrix1/2 selection,
// camera calibration and analog balance — including DNGs whose matrices live in
// the thumbnail IFD while the raw IFD has none (e.g. DJI FC6310S).
static bool validCamMatrix(const float m[9]) {
    for (int i = 0; i < 3; i++) {
        float s = 0;
        for (int j = 0; j < 3; j++) {
            float v = m[i * 3 + j];
            if (v != v || v > 1e6f || v < -1e6f) return false;
            s += v;
        }
        if (s < 0.2f || s > 5.0f) return false;
    }
    return true;
}

// ---------------------------------------------------------------------------
// LibRaw path — handles DNG (incl. tiled/16-bit/OpcodeLists) and many vendor
// RAW formats, including newer Xiaomi Ultra RAW containers.
// ---------------------------------------------------------------------------
static bool decodeWithLibRaw(
    const char* path, bool halfSize, int maxDim, int quality,
    std::vector<int16_t>& out, int* outW, int* outH,
    std::string& makeOut, std::string& modelOut,
    float rgbCamOut[9]
) {
    std::unique_ptr<LibRaw> raw(new (std::nothrow) LibRaw());
    if (!raw) return false;

    libraw_output_params_t& p = raw->imgdata.params;
    p.use_camera_wb   = 1;   // as-shot white balance
    // Keep the RAW linear: disable LibRaw/dcraw's own auto-bright so highlights
    // are not pre-clipped to white. Exposure is handled once, downstream, by the
    // highlight-protected computeAutoGain().
    p.no_auto_bright  = 1;
    p.output_color    = 0;   // keep raw camera RGB (no sRGB conversion)
    p.output_bps      = 16;
    p.gamm[0]         = 1.0; // linear
    p.gamm[1]         = 1.0;
    p.bright          = 1.0;
    p.half_size       = halfSize ? 1 : 0;
    // DCB demosaic suppresses false colour / moire on fine high-contrast detail
    // (thin branches, corrugated roofs) markedly better than the default AHD.
    p.user_qual       = quality;   // 0=Bilinear,1=AHD best,4=DCB

    int err = raw->open_file(path);
    if (err != LIBRAW_SUCCESS) {
        LOGI("libraw open_file failed: %s", libraw_strerror(err));
        raw->recycle();
        return false;
    }
    LOGI("libraw: %s %s, %dx%d, %d colors, compression=%d",
         raw->imgdata.idata.make, raw->imgdata.idata.model,
         raw->imgdata.sizes.width, raw->imgdata.sizes.height,
         raw->imgdata.idata.colors,
         (int)raw->imgdata.sizes.raw_pitch);
    makeOut = raw->imgdata.idata.make;
    modelOut = raw->imgdata.idata.model;

    // Cap the demosaiced intermediate so very large RAWs do not OOM in
    // dcraw_make_mem_image. Force half-resolution decode when the projected
    // output exceeds the pixel budget; preview already uses half-size, so this
    // mainly protects full-resolution exports of 100MP+ files.
    const int64_t rawW = raw->imgdata.sizes.width;
    const int64_t rawH = raw->imgdata.sizes.height;
    int64_t outPix = rawW * rawH;
    if (halfSize) outPix /= 4;
    if (outPix > MAX_DECODE_PIXELS && !halfSize) {
        halfSize = true;
        p.half_size = 1;
        LOGI("large RAW %lldx%lld: forcing half-size decode (> %lld px budget)",
             (long long)rawW, (long long)rawH, (long long)MAX_DECODE_PIXELS);
    }

    err = raw->unpack();
    if (err != LIBRAW_SUCCESS) {
        LOGI("libraw unpack failed: %s", libraw_strerror(err));
        raw->recycle();
        return false;
    }
    err = raw->dcraw_process();
    if (err != LIBRAW_SUCCESS) {
        LOGI("libraw dcraw_process failed: %s", libraw_strerror(err));
        raw->recycle();
        return false;
    }

    for (int i = 0; i < 3; i++) {
        for (int j = 0; j < 3; j++) {
            rgbCamOut[i * 3 + j] = raw->imgdata.color.rgb_cam[i][j];
        }
    }

    int rc = 0;
    libraw_processed_image_t* img = raw->dcraw_make_mem_image(&rc);
    if (!img || rc != LIBRAW_SUCCESS || img->type != LIBRAW_IMAGE_BITMAP ||
        img->bits != 16 || img->colors != 3) {
        LOGE("libraw mem image invalid (rc=%d)", rc);
        if (img) raw->dcraw_clear_mem(img);
        raw->recycle();
        return false;
    }

    const uint16_t* src = (const uint16_t*)(img->data);
    int srcW = (int)img->width;
    int srcH = (int)img->height;

    // Honor maxDim == 0 ("original size") but cap to a safe edge length so
    // huge files cannot allocate an unbounded output buffer.
    int effMaxDim = maxDim;
    if (effMaxDim == 0 && (srcW > SAFE_OUTPUT_MAX_DIM || srcH > SAFE_OUTPUT_MAX_DIM)) {
        effMaxDim = SAFE_OUTPUT_MAX_DIM;
        LOGI("capping original-size output to maxDim=%d (source %dx%d)", effMaxDim, srcW, srcH);
    }
    int dstW, dstH;
    computeTarget(srcW, srcH, effMaxDim, &dstW, &dstH);
    float autoGain = computeAutoGain(src, srcW, srcH);
    downscaleRgb16(src, srcW, srcH, out, dstW, dstH, autoGain);

    raw->dcraw_clear_mem(img);
    raw->recycle();

    *outW = dstW;
    *outH = dstH;
    LOGI("libraw OK: %dx%d -> %dx%d", srcW, srcH, dstW, dstH);
    return true;
}

// ---------------------------------------------------------------------------
// dcraw fallback path (reads a few formats LibRaw rejects).
// ---------------------------------------------------------------------------
static bool readFile(const char* path, std::vector<uint8_t>& out) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return false; }
    long sz = ftell(f);
    if (sz < 0) { fclose(f); return false; }
    fseek(f, 0, SEEK_SET);
    out.resize((size_t)sz);
    size_t rd = sz > 0 ? fread(out.data(), 1, (size_t)sz, f) : 0;
    fclose(f);
    return rd == (size_t)sz;
}

static int parsePpmHeader(const uint8_t* data, size_t size, int* outW, int* outH, int* outMaxVal) {
    if (size < 11 || data[0] != 'P' || data[1] != '6') return -1;
    size_t pos = 2;
    auto skipWs = [&]() {
        while (pos < size) {
            if (isspace(data[pos])) { pos++; continue; }
            if (data[pos] == '#') { while (pos < size && data[pos] != '\n') pos++; continue; }
            break;
        }
    };
    auto readInt = [&]() -> int {
        skipWs();
        int v = 0;
        while (pos < size && isdigit(data[pos])) { v = v * 10 + (data[pos] - '0'); pos++; }
        return v;
    };
    *outW = readInt(); *outH = readInt(); *outMaxVal = readInt();
    if (pos < size && isspace(data[pos])) pos++;
    return (int)pos;
}

static bool decodeWithDcraw(
    const char* input, bool halfSize, int maxDim,
    std::vector<int16_t>& out, int* outW, int* outH
) {
    static char arg0[] = "dcraw";
    static char arg_h[] = "-h";
    static char arg_w[] = "-w";
    static char arg_4[] = "-4";
    static char arg_W[] = "-W";   // no auto-brighten (keep highlight headroom)
    static char arg_o[] = "-o";
    static char arg_0[] = "0";
    static char arg_g[] = "-g";
    static char arg_1a[] = "1";
    static char arg_1b[] = "1";
    char inputArg[4096];
    snprintf(inputArg, sizeof(inputArg), "%s", input);

    char* argv[12];
    int argc = 0;
    argv[argc++] = arg0;
    if (halfSize) argv[argc++] = arg_h;
    argv[argc++] = arg_w;
    argv[argc++] = arg_4;
    argv[argc++] = arg_W;
    argv[argc++] = arg_o;
    argv[argc++] = arg_0;
    // Pure linear output (no dcraw gamma), matching the LibRaw path.
    argv[argc++] = arg_g;
    argv[argc++] = arg_1a;
    argv[argc++] = arg_1b;
    argv[argc++] = inputArg;

    int ret = dcraw_main(argc, argv);
    if (ret != 0) {
        LOGE("dcraw_main returned %d", ret);
        return false;
    }

    std::string ppmPath(input);
    size_t dotPos = ppmPath.find_last_of('.');
    if (dotPos != std::string::npos) ppmPath = ppmPath.substr(0, dotPos);
    ppmPath += ".ppm";

    std::vector<uint8_t> ppmData;
    if (!readFile(ppmPath.c_str(), ppmData)) {
        LOGE("Failed to read PPM %s", ppmPath.c_str());
        return false;
    }

    int srcW = 0, srcH = 0, maxval = 0;
    int dataOffset = parsePpmHeader(ppmData.data(), ppmData.size(), &srcW, &srcH, &maxval);
    if (dataOffset < 0 || maxval != 65535 || srcW <= 0 || srcH <= 0) {
        LOGE("Invalid PPM (w=%d h=%d maxval=%d)", srcW, srcH, maxval);
        remove(ppmPath.c_str());
        return false;
    }

    // Convert big-endian PPM samples to host uint16.
    std::vector<uint16_t> be((size_t)srcW * srcH * 3);
    const uint8_t* p = ppmData.data() + dataOffset;
    for (size_t i = 0; i < be.size(); i++) {
        be[i] = (uint16_t)((p[i * 2] << 8) | p[i * 2 + 1]);
    }
    ppmData.clear();
    ppmData.shrink_to_fit();

    int dstW, dstH;
    computeTarget(srcW, srcH, maxDim, &dstW, &dstH);
    float autoGain = computeAutoGain(be.data(), srcW, srcH);
    downscaleRgb16(be.data(), srcW, srcH, out, dstW, dstH, autoGain);
    remove(ppmPath.c_str());

    *outW = dstW;
    *outH = dstH;
    LOGI("dcraw OK: %dx%d -> %dx%d", srcW, srcH, dstW, dstH);
    return true;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_anycam_mobile_raw_RawDecoder_nativeDecode(
    JNIEnv* env, jclass /*clazz*/,
    jstring jInputPath, jstring /*jWorkDir*/,
    jboolean jHalfSize, jint jMaxDim, jint jQuality
) {
    std::lock_guard<std::mutex> lock(g_decode_mutex);

    const char* input = env->GetStringUTFChars(jInputPath, nullptr);
    if (!input) return nullptr;
    std::string path(input);
    env->ReleaseStringUTFChars(jInputPath, input);

    LOGI("Decoding %s (half=%d, maxDim=%d, qual=%d)", path.c_str(), (int)jHalfSize, (int)jMaxDim, (int)jQuality);

    std::vector<int16_t> rgb16;
    int w = 0, h = 0;
    bool ok = false;
    std::string make, model;
    float rgbCam[9] = {0};
    bool haveCam = false;

    try {
        ok = decodeWithLibRaw(path.c_str(), jHalfSize != 0, jMaxDim, (int)jQuality, rgb16, &w, &h, make, model, rgbCam);
        if (ok) haveCam = validCamMatrix(rgbCam);
    } catch (const std::exception& e) {
        LOGE("libraw threw: %s", e.what());
        ok = false;
    } catch (...) {
        LOGE("libraw threw unknown exception");
        ok = false;
    }

    if (!ok) {
        LOGI("Falling back to dcraw for %s", path.c_str());
        rgb16.clear();
        w = h = 0;
        try {
            ok = decodeWithDcraw(path.c_str(), jHalfSize != 0, jMaxDim, rgb16, &w, &h);
        } catch (...) {
            ok = false;
        }
    }

    if (!ok) {
        LOGE("All decoders failed for %s", path.c_str());
        return nullptr;
    }

    return buildRawImage(env, w, h, rgb16, make, model, haveCam ? rgbCam : nullptr);
}
