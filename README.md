# TXT Tingshu (TXT听书)

A minimal Android reader for Chinese TXT novels, built around listening, with the phone's own text-to-speech engine or downloadable offline voices. It can also search the web with Legado-format book sources that you import yourself, for novels, comics and audiobooks. No account, no ads.

## Download

**[Download the APK (v2.7)](https://github.com/kyle66889/txt-reader/raw/main/apk/txt-tingshu-2.7.apk)**

Requires Android 8.0 or later. Installing over an older version keeps your books and progress. The first time you install it, Android asks you to allow your browser or file manager to install unknown apps.

## Features

- **Import**: pick one or more TXT files, scan a whole folder (including **Download**), or open a TXT from your file manager. UTF-8, GB18030/GBK, Big5 and UTF-16 are detected automatically. A folder scan has **Select all**, marks books you already imported, and leaves out log files (names starting with a date, or lines starting with timestamps). You can still view and pick the files it left out. Files with identical content are listed once.
- **Delete**: one book, several, or the whole shelf. Books are removed from the shelf only, unless you tick a box to delete the original TXT files from the phone as well.
- **Automatic chapters**: recognises headings such as 第X章 / 回 / 节 / 卷, 序章, 楔子, 番外, `Chapter N` and numbered titles. Books without headings are split by length.
- **Reading**: turn pages by tapping the sides, swiping, or using the volume keys (cover, slide or no animation). Adjust font size, line spacing and margins, choose from 5 backgrounds plus night mode, and import your own TTF/OTF fonts.
- **Listening**: reads aloud with any installed Android TTS engine, highlights the current sentence, and turns pages and chapters by itself. It keeps going in the background with the screen off, and works with notification and headset controls. Notification sounds do not interrupt it; calls, alarms and voice recording pause it until they end. A floating bar on the shelf and in the reader, and the system media card, each have an exit button. Engine, voice, speed and pitch are adjustable.
- **Offline voices**: four optional packages: 超文 (60 MB), ZipVoice (163 MB, one low male and one female voice), 角色声 (119 MB, five character voices), and Kokoro (365 MB, 100 female and male voices). Download each once in the app, then listen with no network. They need a reasonably fast phone; ZipVoice and Kokoro need the fastest. 角色声 reads abbreviations such as CEO but skips other English words, and a line that is only an interjection such as “嗯。” can be almost silent.
- **Free classics**: search the [Project Gutenberg](https://www.gutenberg.org) catalog inside the app, with about 440 Chinese and 62,000 English books whose copyright has expired in the US. The catalog is built in, so searching needs no network, and simplified Chinese finds traditional titles. Adding a book downloads it once; after that it works offline like any other TXT. The licence text is removed, hard-wrapped lines are joined into paragraphs, and chapters are detected.
- **Traditional to simplified**: books in traditional Chinese are shown and read in simplified Chinese. Switch back to the original under **界面** (Style) at any time without losing your place.
- **English books**: English and Chinese books each have their own engine and voice, and an English book only offers voices that can read English.
- **Online search**: import book sources in the Legado 3.0 JSON format, search them all at once, and add a result to the shelf. The same book from several sources is shown as one card with title, author, latest chapter and summary. Books whose title and author don't match your search are tucked away at the end. Sources that answer quickly are searched first, and you can stop a search at any time and keep what it found. Chapters are downloaded as you read or listen and stay on the phone, and the next 5 are fetched ahead while listening. You can also download the next 100 before going to bed.
- **Comics**: import Legado comic sources, search from the **漫画** shelf, and read. Scroll up and down through chapters without a break, or turn pages left to right or right to left. Pinch or double-tap to zoom, use the volume keys to move, dim the screen further than the system allows, and jump by chapter or page. Long strips are decoded in pieces, so they don't fill the memory. Your place is kept to the exact spot in a picture, and you can download the next 20 chapters for offline reading.
- **Audiobooks**: play a folder of audio files on the phone (MP3, M4A/M4B, AAC, OGG, Opus, FLAC, WAV and more), or import Legado audio sources and search for audiobooks online. Each folder becomes one book, sorted so that episode 2 comes before episode 10; the files stay where they are and are never copied or deleted. Playback continues with the screen off, with the same sleep timer, media card, headset controls and call handling as reading aloud. Speed from 0.75 to 3 times, skip back 15 or forward 30 seconds, and your place is kept to the second. If the connection drops, the app fetches a fresh address and carries on from the same spot. The next episode is fetched ahead.
- **Download to phone**: for anything added from the web, download one episode, the next 20, or the whole book; novels go 100 chapters at a time or all at once. It continues after you leave the app or turn off the screen, shows progress in a notification, and skips what is already there. The app asks first on mobile data and stops when storage runs low. Downloads stay inside the app and are removed with the book.
- **我的听书 source packages**: paste the link to a package's JSON file in the audio source manager. Unlike Legado sources, a package is not a set of rules but a program written by someone else, and it runs inside this app. The app asks before it downloads one, accepts only https links, and never updates it behind your back. It hides files, reflection and Android interfaces from the package, which stops careless code but is **not a sandbox**: a malicious package could still read this app's data. Import only packages you trust. Packages that need logins, their own settings or other libraries may not work.
- **Three shelves**: novels (**小说**), comics (**漫画**) and audiobooks (**有声书**) each have their own shelf and search, with cover pictures where the source has them. A card at the top takes you back to the last one you opened.
- **Switch source**: while reading a web book, tap **换源** in the top bar to move it to another source. The app checks that your current chapter loads there first, then keeps your place, and carries on reading aloud if it was. If the new source fails, nothing changes. Sources found earlier are remembered with the book, so you can switch back and forth without searching again.
- **Book source manager**: novels, comics and audiobooks each have their own source list, search and manager, and never appear in each other's. If one file mixes them, importing it sorts them for you. Duplicates are skipped on import. One tap checks every source, lists the ones that are unreachable or too slow and selects them, and you confirm before anything is deleted. If nothing can be reached, the app assumes the phone is offline and marks nothing.
- **Sleep timer**: 15, 30, 60 or 90 minutes, or a custom time. It works with the screen off.

The app's interface is in Chinese.

## Usage

1. Tap the middle of the page to open the menu, then tap **听书** (Listen) to start from the current page. Long-press a sentence to start from there.
2. To fall asleep listening, choose a time under **定时关闭** (Sleep timer) and turn the screen off.

To use an offline voice, open the listening panel, tap **引擎** (Engine), choose **离线人声** (Offline voices), and download one. For a package with several voices, then tap **选声音** (Choose voice); tapping a voice in the list selects it and plays it.

To get a free classic, tap the magnifier on the shelf, then **免费名著** (Free classics). Type a title or author, or just scroll; the most downloaded books come first. Tap a book to add it.

For an English book, use the system engine with an English voice, or download the Kokoro offline package, which has three English voices. Other offline packages are not offered because they cannot read English well enough.

To search online, tap the magnifier on the shelf, then **小说书源** (Novel sources) and **导入** (Import). Paste a link or JSON text, or pick a JSON file. With a large collection, run **检测** (Check) once and delete the unreachable sources, because they slow down every search. Long-press a web book on the shelf to update its chapter list or download chapters.

Comics work the same way: open the **漫画** shelf, tap the magnifier, import under **漫画书源**, and search. If you imported a source collection before version 2.1, import it again, because earlier versions skipped the comic sources in it. In a comic, tap the middle of the screen for the menu.

For audiobooks on the phone, open the **有声书** shelf, tap **+** and choose the folder. If a folder only contains subfolders, each subfolder becomes a book, unless they are just numbered parts such as CD1 and CD2. Choose the same folder again to pick up new files. Android does not let you choose the **Download** folder itself, so put the audio in a folder inside it. For online audiobooks, tap the magnifier on the same shelf, import under **有声书源**, and search. Versions before 2.2 skipped audio sources, so import your collection again.

Some websites want you to log in or pass a human check. When a search finds such sources, tap the line above the results to open the website in the app. Log in to your own account or finish the check yourself, then tap **完成** (Done). Some sources bring their own login or settings form instead. Tap **登录/设置** next to the source in the manager (filter by **可以登录** to list them all), or the current source in the switch-source window. You can also long-press a source in the manager, or use **打开原网站** (Open website) in the switch-source window.

If there is no sound with the system engine, or Chinese is not read, search for "Text-to-speech" in the system settings, choose an engine and install its Chinese voice data. A downloaded voice is more reliable overnight than an online one.

If the phone stops reading in the background, set the app's battery usage to **Unrestricted** in the system settings. Some manufacturers close background apps aggressively.

## Book source support

**The app does not include or recommend any book sources.** You choose what to import, and you are responsible for having the right to read it.

Supported: default (JSOUP), CSS, XPath, JSONPath and regex rules, JavaScript rules, `@put`/`@get`, `##` replacement, GET and POST searches, GBK sites, multi-page chapter lists and chapters, pages that need a browser (`webView`, `webJs`, `sourceRegex`), AES/DES/3DES, digest and HMAC functions, login and settings forms (`loginUi`, `loginUrl`, `loginCheckJs`), a fixed list of harmless Java classes for `JavaImporter`, and audio sources in the older format that start the content rule with `$` or `$$`.

Not supported: typed captchas that appear in the middle of a search rather than in the login form, RSA functions, single sources over 500,000 characters, and downloading audio that is streamed in segments (M3U8), which can still be played online. The app does not get around logins, human checks or paid chapters. Source scripts run in a sandbox with no access to files or other Java classes, and with a time limit.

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
| `tts/` | Foreground services for reading aloud and for audiobooks, and their shared state |
| `voice/` | Offline voices: download and install, and a standard Android TTS engine built on sherpa-onnx |
| `library/` | Project Gutenberg catalog search and download |
| `web/` | Book sources: rule engine, script sandbox, source storage and checking, web books |
| `ui/` | Bookshelf, reader, search, source manager, login forms, pagination and page turning |

## Privacy

The app uses the internet to download an offline voice when you ask it to, to download a Project Gutenberg book from gutenberg.org when you add one, and to contact the websites of the book sources you imported when you search, check sources, or read, view and listen to web books, comics and audiobooks. Those websites see your search words and IP address. Many of them use unencrypted HTTP. If you log in to a website inside the app, its cookies are kept on the phone. Only the source you opened the website for can use them, and other imported sources cannot. Scripts in that source can read them, so log in only for sources you trust. What you type into a source's login form is handed to that source's script, which was written by whoever made the source. Use a password you don't use anywhere else. The form's contents are encrypted with a key held by the Android Keystore, other sources cannot read them, and they are erased when you delete the source or import different rules for it. Login data is left out of Android's backup. To log out everywhere, long-press a source in the manager and choose **退出所有网站的登录**. Books and reading progress stay on the phone, apart from Android's own backup if you have it turned on.

Scanning the **Download** folder needs Android's "All files access" permission, because Android 11 and later do not let you pick that folder in the system folder picker. The app asks only when you choose to scan Download. It uses the permission to find TXT files there, and to delete an original file when you ask it to. You can turn the permission off again afterwards, or pick files one by one without it.

## Offline voice credits

- Speech library: [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0), downloaded and checksum-verified during the build.
- 超文: the `zh_CN-chaowen-medium` Piper voice. Its own dataset is CC0, but it was fine-tuned from the Xiao Ya voice, whose dataset is for non-commercial use.
- ZipVoice: `zipvoice-distill-int8-zh-en-emilia` from the sherpa-onnx model releases, based on [ZipVoice](https://github.com/k2-fsa/ZipVoice) (code Apache-2.0). It copies the voice of a short reference clip. The two clips in this repository are themselves synthetic, made with 超文 and with a Kokoro voice, and are not recordings of real people.
- 角色声: `vits-zh-ll` from the sherpa-onnx model releases. The package does not say whose voices it was trained on, or under what licence.
- Kokoro: [`Kokoro-82M-v1.1-zh`](https://huggingface.co/hexgrad/Kokoro-82M-v1.1-zh) by hexgrad, Apache-2.0, from the sherpa-onnx model releases.

The voice models are not part of this repository or the APK. The app downloads them from the sherpa-onnx releases.

## Project Gutenberg

The book list comes from the [Project Gutenberg catalog](https://www.gutenberg.org/ebooks/offline_catalogs.html). The app is not affiliated with Project Gutenberg. The books are in the public domain in the US; if you live elsewhere, check the law in your country before downloading. The traditional-to-simplified table comes from [OpenCC](https://github.com/BYVoid/OpenCC) (Apache-2.0).

## Libraries

Web pages are parsed with [jsoup](https://jsoup.org) (MIT). Source scripts run on [Mozilla Rhino](https://github.com/mozilla/rhino) (MPL 2.0). The rule engine is an independent implementation of the Legado source format and contains no Legado code. The classes under `com.github.eprendre.tingshu` and `com.github.kittinunf.fuel.json` declare the names that 我的听书 packages expect; their implementation was written for this app.

## Changelog

- **2.7**: Switching the source of an audiobook now tries the current episode on every source it finds and marks the ones that play. Explains when a site links to sound files on another company's server that refuses them.
- **2.6**: When a web audiobook does not start, the app no longer waits forever: it tells the sound server which page the link came from, then tries downloading the episode before playing it, and otherwise says why it failed. The player shows the source's name and what it is waiting for, and fits small screens and large text.
- **2.5**: Imports source packages made for the 我的听书 app, after a warning.
- **2.4**: **Download to phone** for web audiobooks, comics and novels, which continues in the background and with the screen off. Plays audiobook sites that fill in the sound link by script, audio sources whose search results are the links themselves, and audio sources with an empty content rule, where the chapter link is the sound. When a site says why an episode cannot be played, the app shows that message.
- **2.3**: Novels, comics and audiobooks each have their own source list and manager. Recognises audio sources that a website has labelled as novels, and older audio rules. Fixes comic sources that keep the comic's ID in a field the app does not show, and links that mix `@json:` with text.
- **2.2**: Adds audiobooks, on a shelf of their own: folders of audio files on the phone, and imported Legado audio sources. They play in the background with the sleep timer, speed control and offline downloads.
- **2.1**: Adds comics from imported Legado comic sources, with a reader for long strips and single pages. Novels and comics have separate shelves and searches. Real cover pictures, a card to continue the last book, a details window before adding a search result, and a cleaner look.
- **2.0**: Adds free classics from Project Gutenberg, with built-in search for Chinese and English books. Books in traditional Chinese can be shown and read in simplified Chinese. English books get their own voice setting, limited to voices that can read English, and Kokoro gains three English voices. English sentences no longer break after "Mr." or in the middle of a word. Notification sounds no longer interrupt listening; only calls, alarms and voice recording pause it, and it resumes by itself. Fixes offline voices going silent after a while: long sentences made memory use grow to 2 GB, and the system then killed the voice engine. If a voice stops responding, the app reconnects it, skips a sentence that keeps breaking it, and as a last resort continues with another voice on the phone.
- **1.9.1**: Fixes a crash with the ZipVoice voices when the speed is above normal. All offline voices are clearer when sped up: they no longer swallow words, and the speed now matches the setting. Lines a voice cannot read, such as rows of symbols, are treated as a pause; several in a row used to stop listening.
- **1.9**: Adds the ZipVoice and 角色声 offline voice packages, seven voices in all. Removes Matcha and frees the space it used; if it was your only offline voice, the app switches back to the system engine. Tapping a voice plays a sample even while listening is paused.
- **1.8**: Adds the Kokoro offline voice package, with 100 Chinese voices to choose from and listen to in the app. Checking book sources is faster: each source is tried once for at most 8 seconds, and slow ones are listed with the unreachable ones. The Download folder can be scanned for books. Only JSON files are shown when importing sources. Removes the "end of chapter" sleep timer.
- **1.7**: Supports book sources with their own login or settings form, including image captchas and saved logins.
- **1.6**: Switching source no longer needs a new search each time, slow sources hold up searches less, and searches can be stopped. Fixes a duplicate book after updating the chapter list of a switched book, a possible crash when switching while listening, and cut-off foreign author names.
- **1.5**: Clearer search results, switching source while reading, and support for many more book sources: browser pages, manual login or verification, and encryption functions.
- **1.4**: Online search with imported Legado-format book sources, and a source manager with duplicate detection and one-tap checking.
- **1.3**: Optional offline voices 超文 and Matcha. Adds the internet permission, used only for that download.
- **1.2**: Duplicate files are merged when importing, select all and delete on the shelf, more reliable log detection in large folders.
- **1.1**: Select all and log filtering when scanning folders, optional deletion of the original file, floating player with an exit button, exit button on the system media card.
- **1.0**: First version.
