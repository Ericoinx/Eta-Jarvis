# Eta-Jarvis

A hands-free AI phone agent for rooted Android. Talk to it, it sees your screen live and acts on it.

## What it does

- **Live screen, 20 fps.** While a voice session runs, the screen is captured at 540 px (short edge) and sampled at a steady 20 fps. The newest frame goes with every request, and after every tap or swipe the next step already sees the result. Works with any OpenAI-compatible chat model. No realtime or "Live" model needed.
- **Continuous voice assistant.** Long-press the power key and just talk. End of speech is detected on the device, the reply is spoken, and it listens again. Silence never ends the session. Stop by tapping the cursor, saying "stop" or "goodbye", or from the notification.
- **Joy cursor.** A small floating cursor shows where it taps, swipes and types, with a bubble for listening, thinking and speaking and the live fps. Touches pass through it and it is hidden from the frames the model sees. Long-press it for the text panel.
- **Acts, doesn't wander.** For "this / here / what's on screen" it answers from the live frame instead of searching apps.
- **Replies in your language.** English UI only.
- **Any model, any provider.** Nothing is locked to a model or a service. No keys are built in.

## Requirements

- Android 14+ (minSdk 34), rooted (KernelSU or Magisk).
- An OpenAI-compatible endpoint for chat, and optionally for transcription.

## Setup

1. Install the APK and grant root, accessibility and overlay permissions.
2. Add your provider in Settings → Model providers.
3. Speech → Voice conversation: turn on conversation mode and live screen.
4. Set Eta as the device assistant so a long-press on the power key starts it.

With root, screen-capture permission is granted once and not asked again.

## Build

```bash
./gradlew assembleDebug
```

## Credits and license

Based on [Eta](https://github.com/Mangi-11/Eta) by Mangi-11, licensed GPL-3.0; this project stays GPL-3.0. The cursor image and motion come from Joyride (MIT, Copyright (c) 2026 Thomas Dimson and contributors), see `NOTICE`.
