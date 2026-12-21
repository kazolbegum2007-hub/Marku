# Makru AI Agent module (ধাপ ২)

ByteLoom Labs-এর Makru-র AI agent। Code on the Go fork-এর ভেতরে আলাদা
module (`:makru-agent`), যাতে upstream merge সহজ থাকে। GPL-3.0 license
আর upstream attribution অপরিবর্তিত। কোনো third-party dependency নেই —
provider HTTP, tools, agent loop, UI, settings সব plain Java/Android API।

Package: `com.byteloomlabs.makru.agent`

- `model/` — ChatMessage, ToolCall, ToolDef, ChatRequest, ChatResponse,
  ProviderConfig (provider type, base URL, API key, model; default
  URL/model সহ)
- `provider/` — AiProvider, ProviderFactory (Claude / OpenAI-compatible /
  Gemini / OpenRouter / custom endpoint)
- `tools/` — ProjectTools (project folder-এর ভেতরে file পড়া/লেখা ইত্যাদি)
- `core/` — AgentLoop (plan → অনুমোদন → tool চালানো → summary, cost limit সহ)
- `settings/` — AgentSettings: provider/model/cost limit plain
  SharedPreferences-এ; API key Android Keystore-এর AES/GCM key দিয়ে
  encrypted — key ফোনের বাইরে যায় না, prefs file কপি হলেও কাজে লাগে না
- `ui/` — MakruAgentActivity (programmatic view, XML layout নেই) আর
  LatestPreviewScreenshot

## Screen-এ যা আছে

- **Project picker** — external storage-এর `CodeOnTheGoProjects` folder
  (IDE-র `Environment.PROJECTS_FOLDER`) থেকে project list; পুরনো
  `AndroidIDEProjects` থাকলে সেটাও দেখায়। নতুন project folder বানানো যায়।
  বেছে নেওয়া project-এর পুরো path দেখায়, পরের বার মনে রাখে।
- **Provider settings** — provider বাছাই (বদলালে default base URL/model
  বসে), base URL, model, API key (password field), cost limit (tokens),
  Save, Test connection (tool-calling আছে কিনা সহ দেখায়)।
- **Chat** — instruction লিখে Send; agent background thread-এ চলে, plan
  এলে Approve/Reject dialog-এ আটকে থাকে, সব event নিচের log-এ আসে,
  শেষে summary। চলার সময় Send বন্ধ থাকে।
- **Screenshot** — Live Preview-তে Screenshot বাটনে তোলা সর্বশেষ
  `makru-preview-*.png` (app-এর external Pictures folder) agent-কে দেওয়া
  হয়, loop-এ `setScreenshotSource` থাকলে।

## সীমা / নোট

- Agent loop চালাতে tool-calling (function calling) ওয়ালা model লাগবে;
  না থাকলে শুধু chat, file বদলাবে না।
- Privacy: code আর instruction provider-এর server-এ যায়। API key শুধু
  provider-এর কাছেই যায়, Keystore-এ encrypted থাকে।
- লোকাল (ফোনের ভেতরের) model এই build-এ নেই।
- IDE entry: main screen-এর "Makru AI Agent" action (`AgentAction.kt`,
  app module-এ, Live Preview-র পরে)।

## Fix1 (step2-fix1)

- Gemini thoughtSignature + functionCall.id সংরক্ষণ, API key header-এ
  (URL-এ নয়); নতুন default model: Gemini `gemini-3.5-flash-lite`,
  Claude `claude-sonnet-5-5`, Cloudflare `@cf/zai-org/glm-4.7-flash`।
  ⚠️ আগে Save করা পুরনো/dead model নাম settings-এ থাকলে নিজে বদলাতে হবে।
- Provider অনুযায়ী আলাদা key/base/model storage; Test connection এখন
  আসল tiny chat দিয়ে যাচাই করে।
- Stop বাটন, checkpoint ছাড়া write/undo বন্ধ, truncated reply-র tool
  call চালানো হয় না, checkpoint record `.makru/checkpoint.json`।
