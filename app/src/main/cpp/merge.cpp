// Multi-frame merge for Trip Cam.
// Takes N YUV_420_888 frames of the same scene (a handheld burst), aligns them
// (global sub-pixel translation), merges with ghost rejection and resamples to the
// output bitmap size (e.g. 50MP -> 24MP, or 12MP -> 24MP), with optional HDR tone map.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <vector>
#include <thread>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <cstdlib>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "TripCamMerge", __VA_ARGS__)

struct Frame {
    const uint8_t* y; const uint8_t* u; const uint8_t* v;
    float dx = 0, dy = 0;  // shift to add to reference coords to land on this frame
};

static inline float clampf(float x, float a, float b) { return x < a ? a : (x > b ? b : x); }

// Box-downsampled luma, factor s.
static std::vector<uint8_t> downsample(const uint8_t* y, int rowStride, int w, int h, int s, int& ow, int& oh) {
    ow = w / s; oh = h / s;
    std::vector<uint8_t> out((size_t)ow * oh);
    for (int j = 0; j < oh; j++) {
        for (int i = 0; i < ow; i++) {
            int sum = 0;
            for (int b = 0; b < s; b += std::max(1, s / 4))
                for (int a = 0; a < s; a += std::max(1, s / 4))
                    sum += y[(size_t)(j * s + b) * rowStride + i * s + a];
            int n = ((s + std::max(1, s / 4) - 1) / std::max(1, s / 4));
            out[(size_t)j * ow + i] = (uint8_t)(sum / (n * n));
        }
    }
    return out;
}

static double sharpness(const std::vector<uint8_t>& img, int w, int h) {
    double e = 0;
    for (int j = 1; j < h; j += 2)
        for (int i = 1; i < w; i += 2)
            e += std::abs(img[j * w + i] - img[j * w + i - 1]) + std::abs(img[j * w + i] - img[(j - 1) * w + i]);
    return e;
}

static double sad(const std::vector<uint8_t>& ref, const std::vector<uint8_t>& img, int w, int h, int sx, int sy, int R) {
    double s = 0; int x0 = R + w / 10, x1 = w - R - w / 10, y0 = R + h / 10, y1 = h - R - h / 10;
    for (int j = y0; j < y1; j += 2)
        for (int i = x0; i < x1; i += 2)
            s += std::abs((int)ref[j * w + i] - (int)img[(j + sy) * w + i + sx]);
    return s;
}

// Returns shift (in small-image pixels, sub-pixel) of img relative to ref.
static void align(const std::vector<uint8_t>& ref, const std::vector<uint8_t>& img, int w, int h, float& fx, float& fy) {
    const int R = 16;
    double best = 1e30; int bx = 0, by = 0;
    // coarse search step 2, then refine
    for (int sy = -R; sy <= R; sy += 2)
        for (int sx = -R; sx <= R; sx += 2) {
            double s = sad(ref, img, w, h, sx, sy, R);
            if (s < best) { best = s; bx = sx; by = sy; }
        }
    int cx = bx, cy = by;
    for (int sy = cy - 2; sy <= cy + 2; sy++)
        for (int sx = cx - 2; sx <= cx + 2; sx++) {
            if (std::abs(sx) > R || std::abs(sy) > R) continue;
            double s = sad(ref, img, w, h, sx, sy, R);
            if (s < best) { best = s; bx = sx; by = sy; }
        }
    fx = bx; fy = by;
    if (std::abs(bx) < R && std::abs(by) < R) {
        double l = sad(ref, img, w, h, bx - 1, by, R), r = sad(ref, img, w, h, bx + 1, by, R);
        double d = l - 2 * best + r; if (d > 0) fx += (float)clampf((float)((l - r) / (2 * d)), -0.5f, 0.5f);
        double t = sad(ref, img, w, h, bx, by - 1, R), b = sad(ref, img, w, h, bx, by + 1, R);
        d = t - 2 * best + b; if (d > 0) fy += (float)clampf((float)((t - b) / (2 * d)), -0.5f, 0.5f);
    }
}

static inline float bilinear(const uint8_t* p, int stride, int w, int h, float x, float y) {
    x = clampf(x, 0, w - 1.001f); y = clampf(y, 0, h - 1.001f);
    int ix = (int)x, iy = (int)y; float fx = x - ix, fy = y - iy;
    const uint8_t* r0 = p + (size_t)iy * stride + ix; const uint8_t* r1 = r0 + stride;
    float a = r0[0] + (r0[1] - r0[0]) * fx, b = r1[0] + (r1[1] - r1[0]) * fx;
    return a + (b - a) * fy;
}

struct Copied { uint8_t* y; uint8_t* u; uint8_t* v; };

static uint8_t* dup(JNIEnv* env, jobject buf) {
    auto* src = (const uint8_t*)env->GetDirectBufferAddress(buf);
    jlong cap = env->GetDirectBufferCapacity(buf);
    if (!src || cap <= 0) return nullptr;
    auto* d = (uint8_t*)malloc((size_t)cap + 64);
    if (d) memcpy(d, src, (size_t)cap);
    return d;
}

// Copies one camera frame out of the ImageReader so the Image can be closed straight away.
extern "C" JNIEXPORT jlong JNICALL
Java_com_trenzterra_tripcam_Native_copyFrame(JNIEnv* env, jclass, jobject y, jobject u, jobject v) {
    auto* c = new Copied{dup(env, y), dup(env, u), dup(env, v)};
    if (!c->y || !c->u || !c->v) { free(c->y); free(c->u); free(c->v); delete c; return 0; }
    return (jlong)c;
}

static void freeAll(JNIEnv* env, jlongArray handles) {
    int n = env->GetArrayLength(handles);
    std::vector<jlong> h(n); env->GetLongArrayRegion(handles, 0, n, h.data());
    for (jlong x : h) if (x) { auto* c = (Copied*)x; free(c->y); free(c->u); free(c->v); delete c; }
}

extern "C" JNIEXPORT void JNICALL
Java_com_trenzterra_tripcam_Native_freeFrames(JNIEnv* env, jclass, jlongArray handles) { freeAll(env, handles); }

static jint mergeImpl(JNIEnv* env, std::vector<Frame>& f, jint yRow, jint uvRow, jint uvPix, jint w, jint h,
                      jobject bitmap, jboolean hdr, jint iso, jbyteArray lutArr, jint lutN);

// Merges copied frames into the bitmap, then frees them.
extern "C" JNIEXPORT jint JNICALL
Java_com_trenzterra_tripcam_Native_mergeFrames(JNIEnv* env, jclass, jlongArray handles,
                                               jint yRow, jint uvRow, jint uvPix, jint w, jint h,
                                               jobject bitmap, jboolean hdr, jint iso, jbyteArray lutArr, jint lutN) {
    int n = env->GetArrayLength(handles);
    if (n <= 0) return -1;
    std::vector<jlong> hs(n); env->GetLongArrayRegion(handles, 0, n, hs.data());
    std::vector<Frame> f(n);
    for (int i = 0; i < n; i++) {
        if (!hs[i]) { freeAll(env, handles); return -2; }
        auto* c = (Copied*)hs[i]; f[i].y = c->y; f[i].u = c->u; f[i].v = c->v;
    }
    jint r = mergeImpl(env, f, yRow, uvRow, uvPix, w, h, bitmap, hdr, iso, lutArr, lutN);
    freeAll(env, handles);
    return r;
}

static jint mergeImpl(JNIEnv* env, std::vector<Frame>& f, jint yRow, jint uvRow, jint uvPix, jint w, jint h,
                      jobject bitmap, jboolean hdr, jint iso, jbyteArray lutArr, jint lutN) {
    int n = (int)f.size();
    std::vector<uint8_t> lut;
    if (lutArr && lutN > 1) {
        lut.resize((size_t)lutN * lutN * lutN * 3);
        env->GetByteArrayRegion(lutArr, 0, (jsize)lut.size(), (jbyte*)lut.data());
    }
    const int LN = lutN;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -3;
    void* px = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != 0) return -4;
    const int ow = info.width, oh = info.height, ostride = info.stride;

    // 1. Align
    int s = std::max(1, w / 1024), sw, sh;
    std::vector<std::vector<uint8_t>> small(n);
    for (int i = 0; i < n; i++) small[i] = downsample(f[i].y, yRow, w, h, s, sw, sh);
    int ref = 0; double bestSharp = -1;
    for (int i = 0; i < n; i++) { double e = sharpness(small[i], sw, sh); if (e > bestSharp) { bestSharp = e; ref = i; } }
    for (int i = 0; i < n; i++) {
        if (i == ref) continue;
        float fx, fy; align(small[ref], small[i], sw, sh, fx, fy);
        f[i].dx = fx * s; f[i].dy = fy * s;
    }
    LOG("merge n=%d %dx%d -> %dx%d ref=%d", n, w, h, ow, oh, ref);

    // 2. Tone curve LUT (gain on luma). HDR frames were shot 1 EV under; lift shadows, roll off highlights.
    float gainLut[256];
    for (int k = 0; k < 256; k++) {
        float L = std::max(k, 1) / 255.f;
        if (!hdr) { gainLut[k] = 1.f; continue; }
        float lin = std::pow(L, 2.2f) * 2.f;                       // restore exposure
        float mapped = lin * (1.f + lin / 4.f) / (1.f + lin);      // extended Reinhard, white = 2
        gainLut[k] = std::pow(mapped, 1 / 2.2f) / L;
    }
    const float sigma = 1.5f + iso / 300.f;           // rough noise level per ISO
    const float T = 6.f + 3.f * sigma;                // ghost threshold
    const float rx = (float)w / ow, ry = (float)h / oh;
    const bool down = rx > 1.05f;
    const float off = down ? 0.25f * rx : 0.f;       // 2x2 taps approximating an area filter

    auto work = [&](int y0, int y1) {
        std::vector<float> wts(n);
        for (int oy = y0; oy < y1; oy++) {
            uint8_t* row = (uint8_t*)px + (size_t)oy * ostride;
            float sy = (oy + 0.5f) * ry - 0.5f;
            for (int ox = 0; ox < ow; ox++) {
                float sx = (ox + 0.5f) * rx - 0.5f;
                float Ysum = 0, Wsum = 0, Usum = 0, Vsum = 0, Yref = 0;
                for (int k = 0; k < n; k++) {
                    int i = (k == 0) ? ref : (k == ref ? 0 : k);
                    float x = sx + f[i].dx, y = sy + f[i].dy, Yv;
                    if (down) {
                        Yv = 0.25f * (bilinear(f[i].y, yRow, w, h, x - off, y - off) + bilinear(f[i].y, yRow, w, h, x + off, y - off) +
                                      bilinear(f[i].y, yRow, w, h, x - off, y + off) + bilinear(f[i].y, yRow, w, h, x + off, y + off));
                    } else Yv = bilinear(f[i].y, yRow, w, h, x, y);
                    float wt;
                    if (k == 0) { Yref = Yv; wt = 1.f; }
                    else { float d = std::abs(Yv - Yref) / T; wt = d >= 1.f ? 0.f : (1.f - d * d); }
                    if (wt <= 0) continue;
                    int cx = std::min(std::max((int)(x * 0.5f + 0.5f), 0), w / 2 - 1);
                    int cy = std::min(std::max((int)(y * 0.5f + 0.5f), 0), h / 2 - 1);
                    size_t ci = (size_t)cy * uvRow + (size_t)cx * uvPix;
                    Ysum += wt * Yv; Usum += wt * f[i].u[ci]; Vsum += wt * f[i].v[ci]; Wsum += wt;
                }
                float Y = Ysum / Wsum, U = Usum / Wsum - 128.f, V = Vsum / Wsum - 128.f;
                float g = gainLut[(int)clampf(Y, 0, 255)];
                float R = (Y + 1.402f * V) * g, G = (Y - 0.344136f * U - 0.714136f * V) * g, B = (Y + 1.772f * U) * g;
                if (!lut.empty()) {
                    float m = LN - 1.f;
                    float fr = clampf(R, 0, 255) / 255.f * m, fg = clampf(G, 0, 255) / 255.f * m, fb = clampf(B, 0, 255) / 255.f * m;
                    int r0 = std::min((int)fr, LN - 2), g0 = std::min((int)fg, LN - 2), b0 = std::min((int)fb, LN - 2);
                    float dr = fr - r0, dg = fg - g0, db = fb - b0;
                    float o[3];
                    for (int c = 0; c < 3; c++) {
                        auto at = [&](int r, int g, int b) { return (float)lut[(((size_t)b * LN + g) * LN + r) * 3 + c]; };
                        float c00 = at(r0, g0, b0) + (at(r0 + 1, g0, b0) - at(r0, g0, b0)) * dr;
                        float c10 = at(r0, g0 + 1, b0) + (at(r0 + 1, g0 + 1, b0) - at(r0, g0 + 1, b0)) * dr;
                        float c01 = at(r0, g0, b0 + 1) + (at(r0 + 1, g0, b0 + 1) - at(r0, g0, b0 + 1)) * dr;
                        float c11 = at(r0, g0 + 1, b0 + 1) + (at(r0 + 1, g0 + 1, b0 + 1) - at(r0, g0 + 1, b0 + 1)) * dr;
                        float a0 = c00 + (c10 - c00) * dg, a1 = c01 + (c11 - c01) * dg;
                        o[c] = a0 + (a1 - a0) * db;
                    }
                    R = o[0]; G = o[1]; B = o[2];
                }
                uint8_t* p = row + ox * 4;
                p[0] = (uint8_t)clampf(R + 0.5f, 0, 255); p[1] = (uint8_t)clampf(G + 0.5f, 0, 255);
                p[2] = (uint8_t)clampf(B + 0.5f, 0, 255); p[3] = 255;
            }
        }
    };
    // leave two cores free for the viewfinder and camera
    int threads = (int)std::max(2u, std::min(6u, std::thread::hardware_concurrency() > 2 ? std::thread::hardware_concurrency() - 2 : 2u));
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; t++) {
        int a = oh * t / threads, b = oh * (t + 1) / threads;
        pool.emplace_back(work, a, b);
    }
    for (auto& t : pool) t.join();

    // Unsharp mask: stronger when we enlarged the image (multi-frame super-resolution), light otherwise.
    const float amount = rx < 0.95f ? 0.7f : (down ? 0.25f : 0.35f);
    {
        const size_t rowBytes = (size_t)ow * 4;
        std::vector<std::vector<uint8_t>> edgeAbove(threads), edgeBelow(threads);
        for (int t = 0; t < threads; t++) {
            int a = oh * t / threads, b = oh * (t + 1) / threads;
            const uint8_t* base = (const uint8_t*)px;
            edgeAbove[t].assign(base + (size_t)std::max(a - 1, 0) * ostride, base + (size_t)std::max(a - 1, 0) * ostride + rowBytes);
            edgeBelow[t].assign(base + (size_t)std::min(b, oh - 1) * ostride, base + (size_t)std::min(b, oh - 1) * ostride + rowBytes);
        }
        auto sharpen = [&](int t, int a, int b) {
            std::vector<uint8_t> prev = edgeAbove[t], cur(rowBytes), next(rowBytes);
            uint8_t* base = (uint8_t*)px;
            if (a >= b) return;
            memcpy(cur.data(), base + (size_t)a * ostride, rowBytes);
            for (int y = a; y < b; y++) {
                if (y + 1 < b) memcpy(next.data(), base + (size_t)(y + 1) * ostride, rowBytes);
                else next = edgeBelow[t];
                uint8_t* out = base + (size_t)y * ostride;
                for (int x = 1; x < ow - 1; x++) {
                    for (int c = 0; c < 3; c++) {
                        int i = x * 4 + c;
                        float blur = (prev[i - 4] + prev[i] * 2 + prev[i + 4] + cur[i - 4] * 2 + cur[i] * 4 + cur[i + 4] * 2 +
                                      next[i - 4] + next[i] * 2 + next[i + 4]) / 16.f;
                        float v = cur[i] + amount * (cur[i] - blur);
                        out[i] = (uint8_t)clampf(v + 0.5f, 0, 255);
                    }
                }
                prev.swap(cur); cur.swap(next);
            }
        };
        std::vector<std::thread> pool2;
        for (int t = 0; t < threads; t++) pool2.emplace_back(sharpen, t, oh * t / threads, oh * (t + 1) / threads);
        for (auto& t : pool2) t.join();
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return ref;
}

// ---------------------------------------------------------------------------------------------
// Photo editor: applies adjustments + a 3D LUT (mixed by strength) to an RGBA bitmap in place.
extern "C" JNIEXPORT jint JNICALL
Java_com_trenzterra_tripcam_Native_applyLook(JNIEnv* env, jclass, jobject bitmap, jbyteArray lutArr, jint lutN, jfloat strength,
                                             jfloat exposure, jfloat contrast, jfloat saturation, jfloat warmth,
                                             jfloat fade, jfloat grain, jfloat vignette, jint seed) {
    std::vector<uint8_t> lut;
    if (lutArr && lutN > 1) { lut.resize((size_t)lutN * lutN * lutN * 3); env->GetByteArrayRegion(lutArr, 0, (jsize)lut.size(), (jbyte*)lut.data()); }
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -1;
    void* px = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != 0) return -2;
    const int W = info.width, H = info.height, S = info.stride, LN = lutN;
    const float expMul = std::pow(2.f, exposure);
    const float cx = W / 2.f, cy = H / 2.f, maxR2 = cx * cx + cy * cy;
    // exposure in (approximately) linear light, everything else on display values
    float lin[256]; for (int i = 0; i < 256; i++) lin[i] = std::pow(i / 255.f, 2.2f);
    auto work = [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            uint8_t* row = (uint8_t*)px + (size_t)y * S;
            for (int x = 0; x < W; x++) {
                uint8_t* p = row + x * 4;
                float c[3];
                for (int k = 0; k < 3; k++) c[k] = std::pow(std::min(1.f, lin[p[k]] * expMul), 1 / 2.2f);
                // warmth: amber <-> blue
                c[0] += warmth * 0.08f; c[2] -= warmth * 0.08f;
                // contrast around mid grey
                for (int k = 0; k < 3; k++) c[k] = (c[k] - 0.5f) * (1.f + contrast) + 0.5f;
                // saturation
                float Y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                for (int k = 0; k < 3; k++) c[k] = clampf(Y + (c[k] - Y) * (1.f + saturation), 0, 1);
                // LUT (film look), blended by strength
                if (!lut.empty() && strength > 0) {
                    float m = LN - 1.f;
                    float fr = c[0] * m, fg = c[1] * m, fb = c[2] * m;
                    int r0 = std::min((int)fr, LN - 2), g0 = std::min((int)fg, LN - 2), b0 = std::min((int)fb, LN - 2);
                    float dr = fr - r0, dg = fg - g0, db = fb - b0;
                    for (int k = 0; k < 3; k++) {
                        auto at = [&](int r, int g, int b) { return lut[(((size_t)b * LN + g) * LN + r) * 3 + k] / 255.f; };
                        float c00 = at(r0, g0, b0) + (at(r0 + 1, g0, b0) - at(r0, g0, b0)) * dr;
                        float c10 = at(r0, g0 + 1, b0) + (at(r0 + 1, g0 + 1, b0) - at(r0, g0 + 1, b0)) * dr;
                        float c01 = at(r0, g0, b0 + 1) + (at(r0 + 1, g0, b0 + 1) - at(r0, g0, b0 + 1)) * dr;
                        float c11 = at(r0, g0 + 1, b0 + 1) + (at(r0 + 1, g0 + 1, b0 + 1) - at(r0, g0 + 1, b0 + 1)) * dr;
                        float a0 = c00 + (c10 - c00) * dg, a1 = c01 + (c11 - c01) * dg;
                        float v = a0 + (a1 - a0) * db;
                        c[k] = c[k] + (v - c[k]) * strength;
                    }
                }
                // fade: lift blacks
                for (int k = 0; k < 3; k++) c[k] = fade * 0.15f + c[k] * (1.f - fade * 0.15f);
                // vignette
                if (vignette > 0) {
                    float dx = x - cx, dy = y - cy; float r2 = (dx * dx + dy * dy) / maxR2;
                    float v = 1.f - vignette * 0.6f * r2 * r2;
                    for (int k = 0; k < 3; k++) c[k] *= v;
                }
                // grain: luminance noise, strongest in the mid-tones
                if (grain > 0) {
                    uint32_t h = (uint32_t)(x * 73856093u) ^ (uint32_t)(y * 19349663u) ^ (uint32_t)(seed * 83492791u);
                    h ^= h >> 13; h *= 0x5bd1e995u; h ^= h >> 15;
                    float n = ((h & 0xffff) / 65535.f - 0.5f) * grain * 0.18f;
                    float Yg = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                    n *= 4.f * Yg * (1.f - Yg) + 0.2f;
                    for (int k = 0; k < 3; k++) c[k] += n;
                }
                for (int k = 0; k < 3; k++) p[k] = (uint8_t)clampf(c[k] * 255.f + 0.5f, 0, 255);
            }
        }
    };
    int threads = (int)std::max(2u, std::min(6u, std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; t++) pool.emplace_back(work, H * t / threads, H * (t + 1) / threads);
    for (auto& t : pool) t.join();
    AndroidBitmap_unlockPixels(env, bitmap);
    return 0;
}
