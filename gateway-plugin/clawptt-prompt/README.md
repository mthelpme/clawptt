# clawptt-prompt

Gives the Rabbit R1 its own system prompt **without** giving it its own agent.

## Why this exists

`chat.send` (the gateway WebSocket method ClawPTT uses) has a closed schema with no
system-prompt field, and neither `sessions.create` nor `sessions.patch` has one. `AgentConfig`
has no prompt field either — an agent's persona *is* its workspace files, so a dedicated agent
would mean a dedicated workspace, losing the main agent's AGENTS.md, memory and skills.
`channels.webchat` is retired (doctor deletes it), so the per-room `systemPrompt` that Matrix and
Telegram use has no hook for this surface.

The `before_prompt_build` hook does have one. It receives `ctx.sessionKey`, runs on the main
agent, and can return `appendSystemContext`.

## Install

    openclaw plugins install --link ./clawptt-prompt-plugin
    openclaw plugins enable clawptt-prompt

### Required: grant conversation access

`before_prompt_build` is a **conversation hook**. Non-bundled plugins must opt in explicitly or
the hook is silently dropped at load — the plugin still reports `Status: loaded` and does nothing.

    resolveConversationAccessAllowed(origin, policy) =
      origin === "bundled" ? policy?.allowConversationAccess !== false
                           : policy?.allowConversationAccess === true;

So the entry in `openclaw.json` must be:

```json
{
  "plugins": {
    "entries": {
      "clawptt-prompt": {
        "enabled": true,
        "hooks": { "allowConversationAccess": true }
      }
    }
  }
}
```

What you are consenting to: that grant gives this plugin read access to conversation content for
the agent, not only ClawPTT sessions — the `:clawptt:` filter runs inside the handler, after the
hook fires. This handler takes `(_event, ctx)` and reads only `ctx.sessionKey`; it never touches
the event payload, so nothing is read in practice. But the grant itself is agent-wide, and every
prompt-capable hook (`before_prompt_build`, `agent_turn_prepare`, `before_model_resolve`) is on
the same gated list, so there is no ungated alternative.

Then restart the gateway. Verify it loaded:

    openclaw plugins inspect clawptt-prompt --runtime --json

Loading is not the same as firing. Confirm the hook actually runs — set `prompt` to something
unmistakable ("Begin every reply with ZEBRA-7"), ask the R1, then ask the same in the web UI and
check the token appears only on the R1. Config is re-read every turn, so no restart is needed
between that test and putting your real prompt back.

## Configure

Nothing is required — the built-in default prompt applies to every ClawPTT session. To customise,
add to `openclaw.json`:

```json
{
  "plugins": {
    "entries": {
      "clawptt-prompt": {
        "config": {
          "prompt": "Answer in 1-3 short sentences. No markdown; everything is read aloud.",
          "byConversation": {
            "7342552a-3d22-4094-b7b0-fdb94d3386f5": "Long-form is fine in this thread.",
            "9027448b-bed3-4d2d-953f-cc9128408b4e": ""
          }
        }
      }
    }
  }
}
```

`byConversation` is keyed by the last segment of the session key (visible in ClawPTT's logs as
`sk=agent:main:clawptt:<device>:<conversation>`). Resolution mirrors `channels.<id>.groups`:
an exact entry wins over `prompt`, and `""` opts that thread out entirely.

`match` (default `":clawptt:"`) selects which sessions this applies to. Every other surface on the
agent — control panel, Matrix, Telegram — is untouched.
