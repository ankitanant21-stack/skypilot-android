# SkyPilot for Android

A lightweight, real-time Android screen-control and visual-guidance assistant inspired by OpenAI's Skydive — powered by **Gemini 2.5 Flash**, Android **AccessibilityService**, and a floating **SYSTEM_ALERT_WINDOW** overlay.

## What It Does
- **Floating Top-Center HUD**: Speak (`SpeechRecognizer`) or type commands over any app, and drag the bar anywhere on screen.
- **Live Screen Understanding**: Captures live screenshots (`AccessibilityService.takeScreenshot`, Android 11+) plus the interactive UI node hierarchy.
- **Act or Guide Mode**:
  - **Act + Guide**: Taps, double-taps, long-presses, swipes, types text, opens apps, and navigates (`Back`, `Home`, `Recents`).
  - **Guide Only**: Draws glowing circles, directional arrows, and callout labels on top of any app without touching anything.
- **Live Steering & Safety**: Send a new message or voice command mid-task to redirect the agent, hit **STOP** to cancel immediately, and review sensitive actions (send, pay, delete) with an inline **Allow / Cancel** confirmation bar.

## Build & Install

### Option A — Build on Android Studio (PC / Mac)
1. Unzip `skypilot-android.zip` and open the folder in **Android Studio**.
2. Let Gradle sync, connect your Android 11+ phone (USB debugging on), and click **Run**.

### Option B — Build APK from Your Phone (No PC Needed)
1. Create a free GitHub repository and upload the unzipped files (including `.github/workflows/build-apk.yml`).
2. Open the **Actions** tab on GitHub and run **Build SkyPilot Android APK**.
3. Download the `skypilot-debug-apk` artifact and install `app-debug.apk` on your Android phone.

## First-Time Setup on Phone
1. Get a free Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey) and paste it in **SkyPilot**.
2. Enable **SkyPilot Screen Control** in Android **Accessibility Settings**.
3. Grant **Display over other apps** and (optionally) **Microphone**.
4. Tap **Launch Floating SkyPilot Bar** and try:
   - *"Open YouTube and search for Class 12 Physics electrostatics"*
   - *"Show me where to turn on dark mode in Settings"* (draws circles/arrows!)
