#include "GlesCompute.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl31.h>
#include <android/log.h>
#include <chrono>
#include <cmath>
#include <cstring>
#include <string>

#define LOG_TAG "OmniCam/GLES"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace omnicam {
namespace {

const char* kAlignSrc = R"GLSL(#version 310 es
layout(local_size_x = 16, local_size_y = 16) in;
layout(r8, binding = 0) uniform readonly highp image2D uBase;
layout(r8, binding = 1) uniform readonly highp image2D uRef;
layout(std430, binding = 2) buffer Motion { vec4 motion[]; };
uniform ivec2 uSize;
uniform int uTile;
uniform int uSearch;
void main() {
    ivec2 tile = ivec2(gl_GlobalInvocationID.xy);
    ivec2 origin = tile * uTile;
    if (origin.x >= uSize.x || origin.y >= uSize.y) return;
    float best = 1e20;
    ivec2 bestv = ivec2(0);
    for (int dy = -uSearch; dy <= uSearch; dy += 2) {
        for (int dx = -uSearch; dx <= uSearch; dx += 2) {
            float sad = 0.0;
            for (int y = 0; y < uTile; y += 2) {
                for (int x = 0; x < uTile; x += 2) {
                    ivec2 pa = clamp(origin + ivec2(x, y), ivec2(0), uSize - 1);
                    ivec2 pb = clamp(pa + ivec2(dx, dy), ivec2(0), uSize - 1);
                    sad += abs(float(imageLoad(uBase, pa).r) - float(imageLoad(uRef, pb).r));
                }
            }
            if (sad < best) {
                best = sad;
                bestv = ivec2(dx, dy);
            }
        }
    }
    int tilesX = (uSize.x + uTile - 1) / uTile;
    motion[tile.y * tilesX + tile.x] = vec4(vec2(bestv), best, 1.0 / (1.0 + best * 0.002));
}
)GLSL";

const char* kAccumSrc = R"GLSL(#version 310 es
layout(local_size_x = 8, local_size_y = 8) in;
layout(r8, binding = 0) uniform readonly highp image2D uFrame;
layout(r32f, binding = 1) uniform writeonly highp image2D uAccum;
layout(r32f, binding = 2) uniform writeonly highp image2D uWeight;
layout(std430, binding = 2) buffer Motion { vec4 motion[]; };
uniform ivec2 uSize;
uniform int uTile;
uniform float uFrameWeight;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= uSize.x || p.y >= uSize.y) return;
    int tilesX = (uSize.x + uTile - 1) / uTile;
    int idx = (p.y / uTile) * tilesX + (p.x / uTile);
    vec4 m = motion[idx];
    if (m.z > 16.0 * 16.0 * 20.0) return;
    ivec2 q = clamp(p + ivec2(m.xy), ivec2(0), uSize - 1);
    float v = float(imageLoad(uFrame, q).r) / 255.0;
    imageStore(uAccum, p, vec4(v * uFrameWeight));
    imageStore(uWeight, p, vec4(uFrameWeight));
}
)GLSL";

const char* kResolveSrc = R"GLSL(#version 310 es
layout(local_size_x = 8, local_size_y = 8) in;
layout(r32f, binding = 0) uniform readonly highp image2D uAccum;
layout(r32f, binding = 1) uniform readonly highp image2D uWeight;
layout(rgba8, binding = 2) uniform writeonly highp image2D uOut;
uniform ivec2 uSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= uSize.x || p.y >= uSize.y) return;
    float acc = imageLoad(uAccum, p).r;
    float w = max(imageLoad(uWeight, p).r, 1e-4);
    float l = acc / w;
    float tm = l / (1.0 + l);
    float g = pow(tm, 1.0 / 2.2);
    imageStore(uOut, p, vec4(vec3(g), 1.0));
}
)GLSL";

GLuint compile(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("Compile error: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

GLuint program(const char* src) {
    GLuint cs = compile(GL_COMPUTE_SHADER, src);
    if (!cs) return 0;
    GLuint p = glCreateProgram();
    glAttachShader(p, cs);
    glLinkProgram(p);
    glDeleteShader(cs);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetProgramInfoLog(p, sizeof(log), nullptr, log);
        LOGE("Link error: %s", log);
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

struct EglContext {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    bool valid = false;

    bool create() {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display == EGL_NO_DISPLAY) return false;
        if (!eglInitialize(display, nullptr, nullptr)) return false;

        const EGLint cfgAttrs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_NONE
        };
        EGLConfig config;
        EGLint n = 0;
        if (!eglChooseConfig(display, cfgAttrs, &config, 1, &n) || n < 1) return false;

        const EGLint ctxAttrs[] = {
            EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL_CONTEXT_MINOR_VERSION, 1,
            EGL_NONE
        };
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctxAttrs);
        if (context == EGL_NO_CONTEXT) return false;

        const EGLint pbAttrs[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
        surface = eglCreatePbufferSurface(display, config, pbAttrs);
        if (surface == EGL_NO_SURFACE) return false;

        if (!eglMakeCurrent(display, surface, surface, context)) return false;
        valid = true;
        return true;
    }

    void destroy() {
        if (display != EGL_NO_DISPLAY) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
            if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
            eglTerminate(display);
        }
        display = EGL_NO_DISPLAY;
        context = EGL_NO_CONTEXT;
        surface = EGL_NO_SURFACE;
        valid = false;
    }
};

GLuint makeTextureR8(int w, int h, const uint8_t* data) {
    GLuint tex = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, w, h);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, data);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    return tex;
}

} // namespace

GLESFuseResult gles_align_and_fuse(const std::vector<FrameView>& frames, int sharpestIndex) {
    GLESFuseResult out;
    if (frames.empty()) return out;
    auto t0 = std::chrono::steady_clock::now();

    EglContext egl;
    if (!egl.create()) {
        LOGE("Sin contexto EGL/GLES 3.1");
        return out;
    }

    const int w = frames[0].width, h = frames[0].height;
    const int tile = 16;
    const int tilesX = (w + tile - 1) / tile;
    const int tilesY = (h + tile - 1) / tile;
    const size_t tileCount = (size_t)tilesX * tilesY;

    GLuint pAlign = program(kAlignSrc);
    GLuint pAccum = program(kAccumSrc);
    GLuint pResolve = program(kResolveSrc);
    if (!pAlign || !pAccum || !pResolve) {
        glDeleteProgram(pAlign);
        glDeleteProgram(pAccum);
        glDeleteProgram(pResolve);
        egl.destroy();
        return out;
    }

    GLuint motionBuf = 0;
    glGenBuffers(1, &motionBuf);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, motionBuf);
    glBufferData(GL_SHADER_STORAGE_BUFFER, (GLsizeiptr)(tileCount * sizeof(float) * 4), nullptr, GL_DYNAMIC_COPY);

    GLuint texAccum = 0, texWeight = 0, texOut = 0;
    glGenTextures(1, &texAccum);
    glBindTexture(GL_TEXTURE_2D, texAccum);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R32F, w, h);

    glGenTextures(1, &texWeight);
    glBindTexture(GL_TEXTURE_2D, texWeight);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R32F, w, h);

    glGenTextures(1, &texOut);
    glBindTexture(GL_TEXTURE_2D, texOut);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h);

    std::vector<float> zero((size_t)w * h, 0.f);
    glBindTexture(GL_TEXTURE_2D, texAccum);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_FLOAT, zero.data());
    glBindTexture(GL_TEXTURE_2D, texWeight);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_FLOAT, zero.data());

    GLuint texBase = makeTextureR8(w, h, frames[sharpestIndex].data);
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, motionBuf);

    int fused = 0;
    for (size_t i = 0; i < frames.size(); ++i) {
        if (frames[i].width != w || frames[i].height != h) continue;
        GLuint texRef = makeTextureR8(w, h, frames[i].data);

        // 1) Estimación de movimiento por mosaicos
        glUseProgram(pAlign);
        glBindImageTexture(0, texBase, 0, GL_FALSE, 0, GL_READ_ONLY, GL_R8);
        glBindImageTexture(1, texRef, 0, GL_FALSE, 0, GL_READ_ONLY, GL_R8);
        glUniform2i(glGetUniformLocation(pAlign, "uSize"), w, h);
        glUniform1i(glGetUniformLocation(pAlign, "uTile"), tile);
        glUniform1i(glGetUniformLocation(pAlign, "uSearch"), 4);
        glDispatchCompute((GLuint)tilesX, (GLuint)tilesY, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);

        // 2) Acumulación alineada con peso (base pesa x2)
        glUseProgram(pAccum);
        glBindImageTexture(0, texRef, 0, GL_FALSE, 0, GL_READ_ONLY, GL_R8);
        glBindImageTexture(1, texAccum, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_R32F);
        glBindImageTexture(2, texWeight, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_R32F);
        glUniform2i(glGetUniformLocation(pAccum, "uSize"), w, h);
        glUniform1i(glGetUniformLocation(pAccum, "uTile"), tile);
        glUniform1f(glGetUniformLocation(pAccum, "uFrameWeight"), (int)i == sharpestIndex ? 2.f : 1.f);
        glDispatchCompute((GLuint)((w + 7) / 8), (GLuint)((h + 7) / 8), 1);
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);

        glDeleteTextures(1, &texRef);
        fused++;
    }

    // 3) Resolución: media ponderada + tone mapping Reinhard
    glUseProgram(pResolve);
    glBindImageTexture(0, texAccum, 0, GL_FALSE, 0, GL_READ_ONLY, GL_R32F);
    glBindImageTexture(1, texWeight, 0, GL_FALSE, 0, GL_READ_ONLY, GL_R32F);
    glBindImageTexture(2, texOut, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_RGBA8);
    glUniform2i(glGetUniformLocation(pResolve, "uSize"), w, h);
    glDispatchCompute((GLuint)((w + 7) / 8), (GLuint)((h + 7) / 8), 1);
    glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_TEXTURE_UPDATE_BARRIER_BIT);

    out.rgba.assign((size_t)w * h * 4, 0);
    GLuint readFbo = 0;
    glGenFramebuffers(1, &readFbo);
    glBindFramebuffer(GL_FRAMEBUFFER, readFbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texOut, 0);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, out.rgba.data());
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(1, &readFbo);

    GLenum err = glGetError();
    if (err != GL_NO_ERROR) {
        LOGE("GL error 0x%x", err);
        out.rgba.clear();
    } else {
        out.width = w;
        out.height = h;
        out.framesFused = fused;
    }

    glDeleteTextures(1, &texBase);
    glDeleteTextures(1, &texAccum);
    glDeleteTextures(1, &texWeight);
    glDeleteTextures(1, &texOut);
    glDeleteBuffers(1, &motionBuf);
    glDeleteProgram(pAlign);
    glDeleteProgram(pAccum);
    glDeleteProgram(pResolve);
    egl.destroy();

    auto t1 = std::chrono::steady_clock::now();
    out.gpuMs = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("GLES fuse: %d frames, %lld ms", fused, (long long)out.gpuMs);
    return out;
}

} // namespace omnicam
