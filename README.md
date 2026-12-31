# TXT Tingshu (TXT听书)

A minimal Android reader for Chinese TXT novels, built around listening with the phone's own text-to-speech engine. No online book sources, no account, no ads, and no internet permission.

## Download

**[Download the APK (v1.0)](https://github.com/kyle66889/txt-reader/releases/download/v1.0/txt-tingshu-1.0.apk)** · [All releases](https://github.com/kyle66889/txt-reader/releases)

Requires Android 8.0 or later. The first time you install it, Android asks you to allow your browser or file manager to install unknown apps.

## Features

- **Import**: pick one or more TXT files, scan a whole folder, or open a TXT from your file manager. UTF-8, GB18030/GBK, Big5 and UTF-16 are detected automatically.
- **Automatic chapters**: recognises headings such as 第X章 / 回 / 节 / 卷, 序章, 楔子, 番外, `Chapter N` and numbered titles. Books without headings are split by length.
- **Reading**: turn pages by tapping the sides, swiping, or using the volume keys (cover, slide or no animation). Adjust font size, line spacing and margins, choose from 5 backgrounds plus night mode, and import your own TTF/OTF fonts.
- **Listening**: reads aloud with any installed Android TTS engine, highlights the current sentence, and turns pages and chapters by itself. It keeps going in the background with the screen off, and works with notification and headset controls. Engine, voice, speed and pitch are adjustable.
- **Sleep timer**: 15, 30, 60 or 90 minutes, a custom time, or the end of the chapter. It works with the screen off.

The app's interface is in Chinese.

## Usage

1. Tap the middle of the page to open the menu, then tap **听书** (Listen) to start from the current page. Long-press a sentence to start from there.
2. To fall asleep listening, choose a time under **定时关闭** (Sleep timer) and turn the screen off.

If there is no sound, or Chinese is not read, search for "Text-to-speech" in the system settings, choose an engine and install its Chinese voice data. A downloaded voice is more reliable overnight than an online one.

If the phone stops reading in the background, set the app's battery usage to **Unrestricted** in the system settings. Some manufacturers close background apps aggressively.

## Build

Needs JDK 17+ and Android SDK 36.

```bash
./gradlew :app:assembleRelease
```

```bash
./gradlew :app:testDebugUnitTest
```

To sign releases with your own key, create `keystore.properties` in the project root with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. Without it, the debug key is used. Do not commit the key or this file.

## Code layout

| Directory | Contents |
|---|---|
| `core/` | Encoding detection, chapter splitting, paragraph formatting, sentence splitting (no Android dependency) |
| `data/` | Bookshelf storage, reading progress, settings |
| `tts/` | Foreground read-aloud service and its state |
| `ui/` | Bookshelf, reader, pagination and page turning |
