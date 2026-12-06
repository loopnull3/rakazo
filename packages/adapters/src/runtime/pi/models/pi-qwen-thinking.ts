import type { Model } from "@earendil-works/pi-ai";

/**
 * Qwen3.5 and later open-weight releases (Qwen3.6-35B-A3B and its GGUF quantizations) as an
 * Ollama tag, a GGUF file name or a Hugging Face repo id. A size such as `qwen3-8b` is not a version.
 */
const QWEN_HYBRID_THINKING = /qwen-?3[._-]?[5-9](?![0-9]*b)/;

/**
 * Whether a self-served model id is a Qwen release that thinks unless its chat template is told
 * otherwise. `reasoning_effort` never reaches that template on llama.cpp, vLLM or SGLang, so these
 * models are always treated as thinking models whose switch is the template's.
 */
export function isQwenHybridThinkingModel(id: string): boolean {
  return QWEN_HYBRID_THINKING.test(id.toLowerCase());
}

/** Qwen's recommended sampling without thinking (instruct mode). */
const QWEN_INSTRUCT_SAMPLING = {
  temperature: 0.7,
  top_p: 0.8,
  top_k: 20,
  min_p: 0,
  presence_penalty: 1.5,
};

/** Qwen's recommended sampling with thinking for precise work such as tool calls and code. */
const QWEN_THINKING_SAMPLING = {
  temperature: 0.6,
  top_p: 0.95,
  top_k: 20,
  min_p: 0,
  presence_penalty: 0,
};

/**
 * Thinking is one switch: off, or on as `high`. The template gets `enable_thinking` and
 * `preserve_thinking`, which keeps earlier turns' reasoning in the prompt as the model was trained,
 * so the server's prompt cache prefix also stays the same from one turn to the next.
 */
export const QWEN_HYBRID_THINKING_PROFILE = {
  compat: {
    supportsDeveloperRole: false,
    supportsReasoningEffort: false,
    thinkingFormat: "qwen-chat-template",
  },
  thinkingLevelMap: { minimal: null, low: null, medium: null },
  samplingParamsByThinkingLevel: {
    off: QWEN_INSTRUCT_SAMPLING,
    high: QWEN_THINKING_SAMPLING,
  },
} satisfies Pick<
  Model<"openai-completions">,
  "compat" | "thinkingLevelMap" | "samplingParamsByThinkingLevel"
>;
