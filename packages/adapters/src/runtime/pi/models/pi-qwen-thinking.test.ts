import { getSupportedThinkingLevels } from "@earendil-works/pi-ai";
import { afterEach, describe, expect, it, vi } from "vitest";
import { localProvider } from "./pi-local-provider.js";
import { openAiCompatibleModel } from "./pi-openai-compatible-provider.js";
import { isQwenHybridThinkingModel } from "./pi-qwen-thinking.js";

afterEach(() => {
  vi.unstubAllEnvs();
});

describe("Qwen hybrid thinking models", () => {
  it("recognizes Qwen3.5 and later however a server names them", () => {
    for (const id of [
      "qwen3.6-35b-a3b",
      "Qwen3.6-35B-A3B-UD-Q4_K_M.gguf",
      "unsloth/Qwen3.6-35B-A3B-GGUF:Q4_K_M",
      "qwen3.6:35b-a3b",
      "qwen/qwen3.6-35b-a3b",
      "qwen3.5-27b",
      "qwen3_6-35b-a3b",
    ]) {
      expect(isQwenHybridThinkingModel(id), id).toBe(true);
    }
  });

  it("leaves earlier Qwen3 releases and other models alone", () => {
    for (const id of [
      "qwen3:4b",
      "qwen3-8b",
      "qwen3-30b-a3b",
      "qwen3-coder-30b-a3b",
      "qwen2.5-7b-instruct",
      "llama3.1:8b",
    ]) {
      expect(isQwenHybridThinkingModel(id), id).toBe(false);
    }
  });

  it("offers thinking as one switch, on a local server without any reasoning declaration", () => {
    vi.stubEnv("RAKAZO_LOCAL_MODELS", "qwen3.6-35b-a3b");
    vi.stubEnv("RAKAZO_LOCAL_REASONING_MODELS", "");
    const model = localProvider()?.getModels()[0];
    expect(model?.reasoning).toBe(true);
    expect(getSupportedThinkingLevels(model!)).toEqual(["off", "high"]);
  });

  it("keeps the chat template switch off other protocols", () => {
    const responses = openAiCompatibleModel(
      "qwen3.6-35b-a3b",
      "http://127.0.0.1:8080/v1",
      false,
      false,
      undefined,
      undefined,
      "responses",
    );
    expect(responses.reasoning).toBe(false);
    expect(responses.compat).toMatchObject({ thinkingFormat: "openai" });
  });
});
