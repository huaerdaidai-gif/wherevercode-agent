// WhereverCode Agent — Android
//
// 本地模型席 B：llama.cpp JNI 桥，符号对应
// wherevercode.agent.core.localmodel.LlamaJni。
//
// 本文件不被当前 Gradle 构建引用（无 externalNativeBuild）：
// 集成席用 NDK + 钉版 llama.cpp 源码按同目录 CMakeLists.txt
// 编出 libwherevercode_llama.so 放进 jniLibs/<abi>/ 后，
// NativeLlamaRuntime 才会从 UNAVAILABLE 转为可加载。
// 未打包/未真机验证前一律 NOT_RUN，不假装已加载权重。
//
// 语义：loadModel 只把权重加载进内存并建 context（闲置不
// 推理）；generate 贪心解码一小段；freeModel 释放全部。

#include <jni.h>
#include <string>
#include <vector>

#include "llama.h"

namespace {

struct JudgeModel {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
};

std::string jstringToUtf8(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

bool decodeTokens(llama_context* ctx, std::vector<llama_token>& tokens) {
    llama_batch batch = llama_batch_get_one(
        tokens.data(), static_cast<int32_t>(tokens.size()));
    return llama_decode(ctx, batch) == 0;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_wherevercode_agent_core_localmodel_LlamaJni_loadModel(
    JNIEnv* env, jobject /*thiz*/, jstring path) {
    const std::string modelPath = jstringToUtf8(env, path);
    if (modelPath.empty()) return 0;

    llama_backend_init();
    llama_model_params modelParams = llama_model_default_params();
    // 权重 mmap 进内存闲置；判断时才真正触页推理。
    modelParams.use_mmap = true;
    llama_model* model =
        llama_model_load_from_file(modelPath.c_str(), modelParams);
    if (model == nullptr) return 0;

    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = 2048;
    ctxParams.n_batch = 512;
    llama_context* ctx = llama_init_from_model(model, ctxParams);
    if (ctx == nullptr) {
        llama_model_free(model);
        return 0;
    }
    auto* holder = new JudgeModel{model, ctx};
    return reinterpret_cast<jlong>(holder);
}

JNIEXPORT jstring JNICALL
Java_wherevercode_agent_core_localmodel_LlamaJni_generate(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring prompt,
    jint maxTokens) {
    auto* holder = reinterpret_cast<JudgeModel*>(handle);
    if (holder == nullptr || holder->model == nullptr ||
        holder->ctx == nullptr) {
        return nullptr;
    }
    const std::string text = jstringToUtf8(env, prompt);
    if (text.empty() || maxTokens <= 0) return nullptr;

    const llama_vocab* vocab = llama_model_get_vocab(holder->model);
    const int32_t nCtx = static_cast<int32_t>(llama_n_ctx(holder->ctx));
    const int32_t budget = nCtx - maxTokens;
    if (budget <= 0) return nullptr;

    std::vector<llama_token> tokens(
        static_cast<size_t>(text.size()) + 8);
    int32_t nTokens = llama_tokenize(
        vocab, text.c_str(), static_cast<int32_t>(text.size()),
        tokens.data(), static_cast<int32_t>(tokens.size()),
        /*add_special=*/true, /*parse_special=*/true);
    if (nTokens < 0) {
        tokens.resize(static_cast<size_t>(-nTokens));
        nTokens = llama_tokenize(
            vocab, text.c_str(), static_cast<int32_t>(text.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()),
            /*add_special=*/true, /*parse_special=*/true);
        if (nTokens < 0) return nullptr;
    }
    tokens.resize(static_cast<size_t>(nTokens));
    if (static_cast<int32_t>(tokens.size()) > budget) {
        // 提示词超窗只保留尾部（规则+状态尾部通常是结论相关段）。
        tokens.erase(
            tokens.begin(),
            tokens.end() - budget);
    }

    llama_memory_clear(llama_get_memory(holder->ctx), true);
    if (!decodeTokens(holder->ctx, tokens)) return nullptr;

    llama_sampler* sampler = llama_sampler_chain_init(
        llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    std::string output;
    for (int32_t i = 0; i < maxTokens; ++i) {
        llama_token token = llama_sampler_sample(sampler, holder->ctx, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(vocab, token)) break;
        char piece[256];
        const int32_t nPiece = llama_token_to_piece(
            vocab, token, piece, sizeof(piece), 0, true);
        if (nPiece > 0) output.append(piece, static_cast<size_t>(nPiece));
        std::vector<llama_token> next{token};
        if (!decodeTokens(holder->ctx, next)) break;
    }
    llama_sampler_free(sampler);
    return env->NewStringUTF(output.c_str());
}

JNIEXPORT void JNICALL
Java_wherevercode_agent_core_localmodel_LlamaJni_freeModel(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* holder = reinterpret_cast<JudgeModel*>(handle);
    if (holder == nullptr) return;
    if (holder->ctx != nullptr) llama_free(holder->ctx);
    if (holder->model != nullptr) llama_model_free(holder->model);
    delete holder;
}

}  // extern "C"
