#include <jni.h>

#include <cstdint>
#include <algorithm>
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
};

struct ModelContext {
    std::string path;
    whisper_context * ctx = nullptr;
};

std::mutex g_mutex;
ModelContext g_model;

const char * const CODING_PROMPT =
    "Transkripsi perintah coding dan istilah teknis: git commit push pull merge rebase branch status remote pull request repository tag release GitHub checkout clone fetch diff docker build run compose container image Dockerfile kubernetes kubectl pod deployment service helm cluster deploy server cloud AWS Azure GCP HTTPS port endpoint API request response JSON YAML HTTP token JWT OAuth CORS frontend backend database SQL query migration schema Redis PostgreSQL MySQL MongoDB cache queue Kafka microservice compile debug log error exception lint coverage test unit refactor code review issue bug feature version dependency package library framework module import export function method class variable string integer boolean array loop async await memory architecture config environment variable CLI terminal shell bash script pipeline CI CD GitHub Actions Terraform Ansible React Next.js Node.js npm TypeScript JavaScript Python Java Kotlin Gradle Android Swift Flutter Go Rust PHP HTML CSS Tailwind Jest Playwright Claude ChatGPT OpenAI LLM prompt embedding AI model fine-tune RAG agent MCP";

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
    if (cancel == nullptr || cancel->env == nullptr || cancel->cancelled == nullptr || cancel->get == nullptr) {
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
    cparams.flash_attn = false;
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

    std::vector<float> audio(samples.size());
    for (size_t i = 0; i < samples.size(); ++i) {
        audio[i] = static_cast<float>(samples[i]) / 32768.0f;
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    whisper_context * ctx = get_model(model);
    if (ctx == nullptr) {
        return env->NewStringUTF("");
    }

    CancelContext cancel{};
    cancel.env = env;
    cancel.cancelled = cancelled;
    if (cancelled != nullptr) {
        jclass cls = env->GetObjectClass(cancelled);
        cancel.get = env->GetMethodID(cls, "get", "()Z");
        env->DeleteLocalRef(cls);
    }

    const int seconds = static_cast<int>((audio.size() + 15999) / 16000);
    const int audio_ctx = std::clamp(((seconds * 50 + 63) / 64) * 64, 64, 1500);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = threads > 0 ? threads : 4;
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
    params.abort_callback = cancelled != nullptr ? is_cancelled : nullptr;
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
