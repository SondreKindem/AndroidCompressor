// JNI bridge to SVT-AV1 (encoding) and libvmaf (scoring), plus plane copies between codec buffers.
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <vector>
#include "EbSvtAv1Enc.h"
extern "C" {
#include "libvmaf/libvmaf.h"
#include "read_json_model.h"
}

namespace {

void fail(JNIEnv *env, const char *what, int code) {
    char msg[160];
    snprintf(msg, sizeof msg, "%s (error %d)", what, code);
    env->ThrowNew(env->FindClass("java/io/IOException"), msg);
}

// Start of a direct buffer, or null with an exception when it cannot hold the plane.
uint8_t *plane(JNIEnv *env, jobject buffer, int offset, int w, int h, int row, int px) {
    auto *p = static_cast<uint8_t *>(env->GetDirectBufferAddress(buffer));
    const jlong need = offset + jlong(h - 1) * row + jlong(w - 1) * px + 1;
    if (!p || offset < 0 || env->GetDirectBufferCapacity(buffer) < need) {
        fail(env, "Video frame buffer is too small", 0);
        return nullptr;
    }
    return p + offset;
}

void copyPlane(const uint8_t *s, int sRow, int sPx, uint8_t *d, int dRow, int dPx, int w, int h) {
    for (int y = 0; y < h; y++, s += sRow, d += dRow) {
        if (sPx == 1 && dPx == 1) memcpy(d, s, w);
        else for (int x = 0; x < w; x++) d[x * dPx] = s[x * sPx];
    }
}

struct Svt {
    EbComponentType *handle = nullptr;
    bool ready = false;
    int w = 0, h = 0;
    ~Svt() {
        if (ready) svt_av1_enc_deinit(handle);
        if (handle) svt_av1_enc_deinit_handle(handle);
    }
};

// Bicubic resampler. VMAF expects small videos to be judged the way a full-size screen shows them.
struct Scaler {
    struct Tap { int at[4]; float weight[4]; };
    std::vector<Tap> xs, ys;
    std::vector<float> rows;

    static std::vector<Tap> taps(int from, int to) {
        std::vector<Tap> out(to);
        for (int i = 0; i < to; i++) {
            const double pos = (i + 0.5) * from / to - 0.5;
            const int base = int(std::floor(pos));
            for (int k = 0; k < 4; k++) {
                const double d = std::fabs(pos - (base - 1 + k)), a = -0.5;
                out[i].weight[k] = float(d <= 1 ? (a + 2) * d * d * d - (a + 3) * d * d + 1
                                                : a * d * d * d - 5 * a * d * d + 8 * a * d - 4 * a);
                out[i].at[k] = std::clamp(base - 1 + k, 0, from - 1);
            }
        }
        return out;
    }

    void run(const uint8_t *s, int row, int w, int h, uint8_t *d, ptrdiff_t dRow, int dw, int dh) {
        if (xs.empty()) { xs = taps(w, dw); ys = taps(h, dh); rows.resize(size_t(dw) * h); }
        for (int y = 0; y < h; y++, s += row) {
            float *o = &rows[size_t(y) * dw];
            for (int x = 0; x < dw; x++) {
                const Tap &t = xs[x];
                o[x] = s[t.at[0]] * t.weight[0] + s[t.at[1]] * t.weight[1] + s[t.at[2]] * t.weight[2] + s[t.at[3]] * t.weight[3];
            }
        }
        for (int y = 0; y < dh; y++, d += dRow) {
            const Tap &t = ys[y];
            const float *r[4];
            for (int k = 0; k < 4; k++) r[k] = &rows[size_t(t.at[k]) * dw];
            for (int x = 0; x < dw; x++) {
                const float v = r[0][x] * t.weight[0] + r[1][x] * t.weight[1] + r[2][x] * t.weight[2] + r[3][x] * t.weight[3];
                d[x] = uint8_t(std::clamp(v + 0.5f, 0.0f, 255.0f));
            }
        }
    }
};

struct Vmaf {
    VmafContext *ctx = nullptr;
    VmafModel *model = nullptr;
    int w = 0, h = 0, outW = 0, outH = 0;
    unsigned frames = 0;
    Scaler scaler;
    ~Vmaf() {
        if (ctx) vmaf_close(ctx);
        if (model) vmaf_model_destroy(model);
    }
    int picture(VmafPicture *p, const uint8_t *luma, int row) {
        const int e = vmaf_picture_alloc(p, VMAF_PIX_FMT_YUV400P, 8, outW, outH);
        if (e) return e;
        auto *d = static_cast<uint8_t *>(p->data[0]);
        if (outW == w && outH == h) copyPlane(luma, row, 1, d, int(p->stride[0]), 1, w, h);
        else scaler.run(luma, row, w, h, d, p->stride[0], outW, outH);
        return 0;
    }
};

}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_dev_compressor_video_Native_##name

FN(void, copyPlane)(JNIEnv *env, jobject, jobject src, jint sOff, jint sRow, jint sPx,
                    jobject dst, jint dOff, jint dRow, jint dPx, jint w, jint h) {
    const uint8_t *s = plane(env, src, sOff, w, h, sRow, sPx);
    uint8_t *d = s ? plane(env, dst, dOff, w, h, dRow, dPx) : nullptr;
    if (d) copyPlane(s, sRow, sPx, d, dRow, dPx, w, h);
}

FN(jlong, svtOpen)(JNIEnv *env, jobject, jint w, jint h, jint fpsMilli, jint crf, jint preset, jint keyInterval,
                   jint parallelism, jint primaries, jint transfer, jint matrix, jboolean fullRange) {
    auto s = std::make_unique<Svt>();
    EbSvtAv1EncConfiguration c{};
    int e = svt_av1_enc_init_handle(&s->handle, &c);
    if (e != EB_ErrorNone) { fail(env, "AV1 encoder did not start", e); return 0; }
    s->w = w;
    s->h = h;
    c.source_width = w;
    c.source_height = h;
    c.frame_rate_numerator = fpsMilli;
    c.frame_rate_denominator = 1000;
    c.encoder_bit_depth = 8;
    c.encoder_color_format = EB_YUV420;
    c.enc_mode = int8_t(preset);
    c.rate_control_mode = 0;
    c.aq_mode = 2;  // CRF
    c.qp = crf;
    c.intra_period_length = keyInterval;
    c.level_of_parallelism = parallelism;
    c.color_primaries = EbColorPrimaries(primaries);
    c.transfer_characteristics = EbTransferCharacteristics(transfer);
    c.matrix_coefficients = EbMatrixCoefficients(matrix);
    c.color_range = fullRange ? EB_CR_FULL_RANGE : EB_CR_STUDIO_RANGE;
    e = svt_av1_enc_set_parameter(s->handle, &c);
    if (e != EB_ErrorNone) { fail(env, "AV1 encoder rejected this video", e); return 0; }
    e = svt_av1_enc_init(s->handle);
    if (e != EB_ErrorNone) { fail(env, "AV1 encoder did not start", e); return 0; }
    s->ready = true;
    return reinterpret_cast<jlong>(s.release());
}

FN(jbyteArray, svtHeader)(JNIEnv *env, jobject, jlong handle) {
    auto *s = reinterpret_cast<Svt *>(handle);
    EbBufferHeaderType *b = nullptr;
    const int e = svt_av1_enc_stream_header(s->handle, &b);
    if (e != EB_ErrorNone || !b) { fail(env, "AV1 encoder gave no header", e); return nullptr; }
    jbyteArray out = env->NewByteArray(jsize(b->n_filled_len));
    if (out) env->SetByteArrayRegion(out, 0, jsize(b->n_filled_len), reinterpret_cast<jbyte *>(b->p_buffer));
    svt_av1_enc_stream_header_release(b);
    return out;
}

// Planar 4:2:0 without padding. Null marks the end of the video.
FN(void, svtSend)(JNIEnv *env, jobject, jlong handle, jobject i420, jlong index) {
    auto *s = reinterpret_cast<Svt *>(handle);
    EbBufferHeaderType b{};
    b.size = sizeof b;
    EbSvtIOFormat io{};
    if (i420) {
        const int size = s->w * s->h;
        uint8_t *p = plane(env, i420, 0, size * 3 / 2, 1, 0, 1);
        if (!p) return;
        io.luma = p;
        io.cb = p + size;
        io.cr = io.cb + size / 4;
        io.y_stride = s->w;
        io.cb_stride = io.cr_stride = s->w / 2;
        b.p_buffer = reinterpret_cast<uint8_t *>(&io);
        b.n_filled_len = size * 3 / 2;
        b.pts = index;
        b.pic_type = EB_AV1_INVALID_PICTURE;
    } else {
        b.flags = EB_BUFFERFLAG_EOS;
    }
    const int e = svt_av1_enc_send_picture(s->handle, &b);
    if (e != EB_ErrorNone) fail(env, "AV1 encoder failed", e);
}

// info receives frame index, key frame (0/1) and end of stream (0/1). Null means nothing is ready yet.
FN(jbyteArray, svtReceive)(JNIEnv *env, jobject, jlong handle, jboolean finishing, jlongArray info) {
    auto *s = reinterpret_cast<Svt *>(handle);
    EbBufferHeaderType *b = nullptr;
    const int e = svt_av1_enc_get_packet(s->handle, &b, finishing);
    if (e == EB_NoErrorEmptyQueue) return nullptr;
    if (e != EB_ErrorNone || !b) { fail(env, "AV1 encoder failed", e); return nullptr; }
    const jlong values[3] = {b->pts, b->pic_type == EB_AV1_KEY_PICTURE, (b->flags & EB_BUFFERFLAG_EOS) != 0};
    env->SetLongArrayRegion(info, 0, 3, values);
    jbyteArray out = env->NewByteArray(jsize(b->n_filled_len));
    if (out) env->SetByteArrayRegion(out, 0, jsize(b->n_filled_len), reinterpret_cast<jbyte *>(b->p_buffer));
    svt_av1_enc_release_out_buffer(&b);
    return out;
}

FN(void, svtClose)(JNIEnv *, jobject, jlong handle) { delete reinterpret_cast<Svt *>(handle); }

FN(jlong, vmafOpen)(JNIEnv *env, jobject, jbyteArray json, jint w, jint h, jint outW, jint outH, jint threads) {
    auto v = std::make_unique<Vmaf>();
    v->w = w; v->h = h; v->outW = outW; v->outH = outH;
    VmafConfiguration c{};
    c.log_level = VMAF_LOG_LEVEL_ERROR;
    c.n_threads = threads;
    int e = vmaf_init(&v->ctx, c);
    if (!e) {
        std::vector<char> text(env->GetArrayLength(json));
        env->GetByteArrayRegion(json, 0, jsize(text.size()), reinterpret_cast<jbyte *>(text.data()));
        VmafModelConfig mc{};
        mc.name = "vmaf";
        e = vmaf_read_json_model_from_buffer(&v->model, &mc, text.data(), int(text.size()));
    }
    if (!e) e = vmaf_use_features_from_model(v->ctx, v->model);
    if (e) { fail(env, "VMAF did not start", e); return 0; }
    return reinterpret_cast<jlong>(v.release());
}

FN(void, vmafPush)(JNIEnv *env, jobject, jlong handle, jobject ref, jint refOff, jint refRow,
                   jobject dist, jint distOff, jint distRow) {
    auto *v = reinterpret_cast<Vmaf *>(handle);
    const uint8_t *r = plane(env, ref, refOff, v->w, v->h, refRow, 1);
    const uint8_t *d = r ? plane(env, dist, distOff, v->w, v->h, distRow, 1) : nullptr;
    if (!d) return;
    VmafPicture a{}, b{};
    int e = v->picture(&a, r, refRow);
    if (e) { fail(env, "VMAF ran out of memory", e); return; }
    e = v->picture(&b, d, distRow);
    if (e) { vmaf_picture_unref(&a); fail(env, "VMAF ran out of memory", e); return; }
    e = vmaf_read_pictures(v->ctx, &a, &b, v->frames);
    if (e) { fail(env, "VMAF failed", e); return; }
    v->frames++;
}

FN(jdouble, vmafScore)(JNIEnv *env, jobject, jlong handle) {
    auto *v = reinterpret_cast<Vmaf *>(handle);
    double score = 0;
    int e = v->frames ? vmaf_read_pictures(v->ctx, nullptr, nullptr, 0) : -1;
    if (!e) e = vmaf_score_pooled(v->ctx, v->model, VMAF_POOL_METHOD_MEAN, &score, 0, v->frames - 1);
    if (e) fail(env, "VMAF failed", e);
    return score;
}

FN(void, vmafClose)(JNIEnv *, jobject, jlong handle) { delete reinterpret_cast<Vmaf *>(handle); }
