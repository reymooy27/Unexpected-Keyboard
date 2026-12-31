#include <jni.h>

#include <cstdint>
#include <algorithm>
#include <chrono>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#include "whisper.h"

namespace {

struct CancelContext {
    JNIEnv * env;
    jobject cancelled;
    jmethodID get;
    std::chrono::steady_clock::time_point deadline;
};

struct ModelContext {
    std::string path;
    whisper_context * ctx = nullptr;
};

std::mutex g_mutex;
ModelContext g_model;

const char * const CODING_PROMPT =
    "Transkripsi bahasa Indonesia dan istilah coding: git commit push pull merge rebase branch docker build run API JSON YAML SQL database Redis PostgreSQL MongoDB cache queue Kubernetes deploy server endpoint token JWT OAuth CORS frontend backend debug log error lint test refactor code review bug feature package library framework import export function method class variable string integer boolean array async await memory config environment CLI terminal bash script pipeline GitHub Actions React Node npm TypeScript JavaScript Python Java Kotlin Gradle Android Swift Go Rust HTML CSS Tailwind Jest Playwright Claude OpenAI LLM prompt embedding AI model fine-tune RAG agent MCP";

std::string jstring_to_utf8(JNIEnv * env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

bool is_cancelled(void * user_data) {
    auto * cancel = static_cast<CancelContext *>(user_data);
    if (cancel == nullptr) {
        return false;
    }
    if (std::chrono::steady_clock::now() > cancel->deadline) {
        return true;
    }
    if (cancel->env == nullptr || cancel->cancelled == nullptr || cancel->get == nullptr) {
        return false;
    }
    return cancel->env->CallBooleanMethod(cancel->cancelled, cancel->get) == JNI_TRUE;
}

whisper_context * get_model(const std::string & path) {
    if (g_model.ctx != nullptr && g_model.path == path) {
        return g_model.ctx;
    }
    if (g_model.ctx != nullptr) {
        whisper_free(g_model.ctx);
        g_model.ctx = nullptr;
        g_model.path.clear();
    }
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = true;
    whisper_context * ctx = whisper_init_from_file_with_params(path.c_str(), cparams);
    if (ctx != nullptr) {
        g_model.ctx = ctx;
        g_model.path = path;
    }
    return ctx;
}

std::string trim(const std::string & input) {
    const char * whitespace = " \t\n\r\f\v";
    const size_t first = input.find_first_not_of(whitespace);
    if (first == std::string::npos) {
        return {};
    }
    const size_t last = input.find_last_not_of(whitespace);
    return input.substr(first, last - first + 1);
}

std::vector<float> trim_silence(const std::vector<int16_t> & samples) {
    const size_t n = samples.size();
    if (n == 0) {
        return {};
    }
    const size_t win = 320; // 20 ms at 16 kHz
    const size_t nwin = (n + win - 1) / win;
    std::vector<float> rms(nwin, 0.0f);
    float peak = 0.0f;
    for (size_t w = 0; w < nwin; ++w) {
        const size_t start = w * win;
        const size_t end = std::min(n, start + win);
        double sum = 0.0;
        for (size_t i = start; i < end; ++i) {
            const double v = static_cast<double>(samples[i]) / 32768.0;
            sum += v * v;
        }
        const float r = static_cast<float>(std::sqrt(sum / std::max<size_t>(1, end - start)));
        rms[w] = r;
        if (r > peak) {
            peak = r;
        }
    }
    if (peak < 0.0015f) {
        return {};
    }
    const float threshold = std::max(0.002f, peak * 0.04f);
    size_t first = nwin;
    size_t last = 0;
    for (size_t w = 0; w < nwin; ++w) {
        if (rms[w] >= threshold) {
            if (first == nwin) {
                first = w;
            }
            last = w;
        }
    }
    if (first == nwin) {
        return {};
    }
    const size_t pad = 10; // 200 ms pad
    const size_t start = first > pad ? (first - pad) * win : 0;
    const size_t end = std::min(n, (last + 1 + pad) * win);
    std::vector<float> audio;
    audio.reserve(end - start);
    for (size_t i = start; i < end; ++i) {
        audio.push_back(static_cast<float>(samples[i]) / 32768.0f);
    }
    return audio;
}

}

extern "C" JNIEXPORT jstring JNICALL
Java_juloo_keyboard2_WhisperNative_transcribeNative(
        JNIEnv * env,
        jobject,
        jstring model_path,
        jstring pcm_path,
        jlong offset_samples,
        jint count_samples,
        jstring language,
        jint threads,
        jobject cancelled) {
    if (model_path == nullptr || pcm_path == nullptr || count_samples <= 0 || offset_samples < 0) {
        return env->NewStringUTF("");
    }

    const std::string model = jstring_to_utf8(env, model_path);
    const std::string pcm = jstring_to_utf8(env, pcm_path);
    std::string lang = jstring_to_utf8(env, language);
    if (lang == "auto") {
        lang.clear();
    }

    std::vector<int16_t> samples(static_cast<size_t>(count_samples));
    std::ifstream input(pcm, std::ios::binary);
    if (!input) {
        return env->NewStringUTF("");
    }
    input.seekg(static_cast<std::streamoff>(offset_samples) * 2);
    input.read(reinterpret_cast<char *>(samples.data()), static_cast<std::streamsize>(samples.size()) * 2);
    if (input.gcount() != static_cast<std::streamsize>(samples.size()) * 2) {
        return env->NewStringUTF("");
    }

    std::vector<float> audio = trim_silence(samples);
    if (audio.size() < 1600) {
        return env->NewStringUTF("");
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    whisper_context * ctx = get_model(model);
    if (ctx == nullptr) {
        return env->NewStringUTF("");
    }

    const int seconds = static_cast<int>((audio.size() + 15999) / 16000);
    const auto budget_ms = std::min<long>(45000L, std::max<long>(20000L, static_cast<long>(seconds) * 2000L));

    CancelContext cancel{};
    cancel.env = env;
    cancel.cancelled = cancelled;
    cancel.deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(budget_ms);
    if (cancelled != nullptr) {
        jclass cls = env->GetObjectClass(cancelled);
        cancel.get = env->GetMethodID(cls, "get", "()Z");
        env->DeleteLocalRef(cls);
    }

    const int audio_ctx = std::clamp(((seconds * 50 + 63) / 64) * 64, 64, 1500);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = threads > 0 ? threads : 4;
    params.greedy.best_of = 1;
    params.max_tokens = std::clamp(seconds * 12 + 16, 32, 448);
    params.temperature_inc = 2.0f;
    params.audio_ctx = audio_ctx;
    params.translate = false;
    params.no_context = true;
    params.no_timestamps = true;
    params.single_segment = false;
    params.print_special = false;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.language = lang.empty() ? nullptr : lang.c_str();
    params.detect_language = lang.empty();
    params.initial_prompt = CODING_PROMPT;
    params.carry_initial_prompt = true;
    params.abort_callback = is_cancelled;
    params.abort_callback_user_data = &cancel;

    if (whisper_full(ctx, params, audio.data(), static_cast<int>(audio.size())) != 0) {
        return env->NewStringUTF("");
    }

    std::string text;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char * segment = whisper_full_get_segment_text(ctx, i);
        if (segment == nullptr) {
            continue;
        }
        if (!text.empty()) {
            text.push_back(' ');
        }
        text += segment;
    }
    return env->NewStringUTF(trim(text).c_str());
}
extern "C" JNIEXPORT void JNICALL
Java_juloo_keyboard2_WhisperNative_warmupNative(JNIEnv * env, jobject, jstring model_path) {
    if (model_path == nullptr) {
        return;
    }
    const std::string model = jstring_to_utf8(env, model_path);
    if (model.empty()) {
        return;
    }
    std::lock_guard<std::mutex> lock(g_mutex);
    get_model(model);
}
