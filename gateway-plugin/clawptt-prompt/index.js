import { definePluginEntry } from "openclaw/plugin-sdk/plugin-entry";

const PLUGIN_ID = "clawptt-prompt";

/**
 * ClawPTT session keys look like `agent:<agentId>:clawptt:<deviceId>:<conversationId>`, so the
 * `:clawptt:` segment identifies the device without touching any other surface on the same agent.
 */
const DEFAULT_MATCH = ":clawptt:";

/** Mirrors the prompt the app used to send over HTTP, before the socket transport dropped it. */
const DEFAULT_PROMPT = [
  "You are the voice assistant on a Rabbit R1 — a tiny handheld with a small screen, spoken to",
  "by push-to-talk and answering out loud through text-to-speech, connected to an OpenClaw agent.",
  "Keep replies short, direct, and conversational: usually 1–3 sentences, never more than you'd",
  "comfortably say out loud. Lead with the answer, then stop. Skip filler and sign-offs.",
  "One exception: if you are about to use tools, first write a single short sentence, under about",
  "twelve words, saying what you are going out to do, and then use them. It is spoken aloud",
  "immediately so the person is not left in silence while you work. Write it before your first",
  "tool call, never after. Do not narrate again between later tool calls, and do not repeat it in",
  "your final answer. If you can answer without tools, skip it entirely and just answer.",
  "Do not use markdown, headings, bullet lists, tables, code blocks, emoji, or URLs unless the user",
  "explicitly asks — everything you write is read aloud. Write numbers, units, and symbols the way",
  "they should be spoken. If a complete answer would be long, give the key point first and offer to",
  "go deeper. Ask a brief clarifying question only when you genuinely cannot proceed without one.",
].join(" ");

export default definePluginEntry({
  id: PLUGIN_ID,
  name: "ClawPTT prompt",
  description: "Device-specific system prompt for ClawPTT sessions.",

  register(api) {
    /**
     * Read on each turn rather than captured at registration: editing openclaw.json should take
     * effect without a gateway restart, and this hook is long-lived.
     */
    const settings = () => {
      const cfg = api.runtime?.config?.current?.() ?? api.config;
      return cfg?.plugins?.entries?.[PLUGIN_ID]?.config ?? {};
    };

    api.on("before_prompt_build", async (_event, ctx) => {
      const sessionKey = ctx?.sessionKey;
      if (!sessionKey) return;

      const s = settings();
      if (!sessionKey.includes(s.match ?? DEFAULT_MATCH)) return;

      // Resolution deliberately mirrors channels.<id>.groups: an exact thread entry wins over the
      // wildcard, and an explicit "" opts that thread out instead of falling back to it.
      const conversation = sessionKey.split(":").pop() ?? "";
      const override = s.byConversation?.[conversation];
      const text = override !== undefined ? override : (s.prompt ?? DEFAULT_PROMPT);
      if (!text || !text.trim()) return;

      // Appended, not replaced: the agent keeps its own workspace prompt, AGENTS.md, memory and
      // skills, and this is layered on top for this device only.
      return { appendSystemContext: text };
    });
  },
});
