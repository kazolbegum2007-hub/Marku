# Makru Live Preview module (ধাপ ১)

ByteLoom Labs-এর Makru-র live preview engine। Code on the Go fork-এর
ভেতরে আলাদা module (`:makru-preview`), যাতে upstream merge সহজ থাকে।
GPL-3.0 license আর upstream attribution অপরিবর্তিত।

- `preview-api/` — guest app যেই API দিয়ে লেখা হবে
  (PreviewScreen, PreviewContext)
- `preview-host/` — LivePreviewView (DexClassLoader দিয়ে আলাদা guest
  APK load, virtual device preset, screen stack, virtual back,
  screenshot, log/error callback) আর MakruPreviewActivity
- `src/main/assets/guest.apk` — ধাপ ০-র sample guest (২ screen)
- IDE entry: main screen-এর "Makru Live Preview" action
  (`LivePreviewAction.kt`, app module-এ)

ধাপ ০ ফোনে ৬/৬ pass (vivo I2302, Android 16)। সীমা: guest screen
PreviewScreen API ব্যবহার করে, পুরো Activity lifecycle নয়।
AI agent ধাপ ২-তে এই module-এর loadGuest/goBack/captureScreenshot
আর Callback tool হিসেবে ব্যবহার করবে।
