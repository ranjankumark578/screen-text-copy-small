# Screen Text Copy

Select and copy text from the screen or any image, offline. Copy / Translate / Share / Select all.

Build: Actions tab > **build** > Run workflow.

- `lib/`, `test/`, `pubspec.yaml`: Windows app (Flutter)
- `android/`: Android app (Kotlin)
- `docs/`: privacy page

## Windows notes

# Screen Text Copy for Windows

The Windows version of the Android app: select, copy and translate text from your screen or any image.
Same floating Copy / Translate / Share / Save / Select all pill, same bottom sheet (tap its handle to minimize),
same multi-language reading (English, Hindi, Nepali, Chinese, Japanese, Korean), same enhanced second read for blurry
text, same MyMemory translation with a consent notice, and a clean state every time it opens.

## How to use
- Press **Ctrl+Alt+T** anywhere (keep the window open or minimized), or click **Capture the screen now**. The screen freezes.
- Drag over the words. The selected text shows at the bottom while you drag. Choose **Copy**, **Translate**, **Share** (the sharing options Windows offers for text; if none, it opens a new e-mail with the text), **Save** (writes a .txt) or **Select all**.
- **Esc** closes. **Open an image** works on any picture file.

## Differences from Android (Windows has no assistant gesture or Share menu)
- Starts from a hotkey, a button or "Open with", not the assistant gesture.
- Share uses what Windows offers for text (it can differ by Windows version), with an e-mail fallback; Save to .txt is extra.
- Reads the primary monitor only.
- Text is read with the bundled Tesseract, not Google ML Kit, so results on the same screen can differ a little.

## Build it (GitHub Actions, manual)
1. Upload everything to the root of a GitHub repository, including `.github`.
2. Open **Actions > build > Run workflow**. It generates the Windows runner, analyzes, runs the tests, builds,
   bundles Tesseract and the language data, runs a check that the bundled OCR starts, and packages the MSIX.
3. Download **screen-text-copy-windows** (portable zip, runs anywhere) or **screen-text-copy-store-msix** (for the Store).
4. If a step fails, open it in the Actions log and send me the error text.

## Before the first Microsoft Store upload
- In `pubspec.yaml` > `msix_config`, replace the three values marked PARTNER CENTER with the ones shown in
  Partner Center > your app > Product identity (publisher display name, identity name, publisher `CN=...`).
- Host `docs/privacy.html` and put the real address in `lib/main.dart` (`kPrivacyUrl`) and in the Store listing.
- Replace `assets/logo.png` with your own artwork (the included one is a plain placeholder). Provide your own screenshots.
- Do not use "Google", "Lens" or other trademarks in the name or listing.
- Read MyMemory's current terms of use for app use; see Store checklist below.
- The Store signs the uploaded MSIX for you. To test the MSIX on your own PC you need a signing certificate; the portable zip needs none.

## Android notes

# Screen Text Copy
Copy text from any image or screen on Android. Offline, private, on request.

## How it works
1. You set the app as your **digital assistant** and enable **Use screenshot**.
2. Invoke the assistant (e.g. long-press home/power). Android gives the app a screenshot.
3. ML Kit finds each word on-device; the app shows the frozen screen with selectable words.
4. Drag over words, tap **Copy**. The layer closes.

No permissions, no network, no ads, no accounts.

## Build
```
cd android && gradle assembleDebug
```
Before publishing: replace the privacy URL in `android/App.kt`, host a privacy policy, and keep `targetSdk` at the level Google Play currently requires.

## Store checklist

# Store checklist: Screen Text Copy

No one can promise a store will never raise an issue. This list covers what store policies and reviewers commonly check,
and what in this project still needs your input. It is not legal advice.

## Must do before the first upload (Google Play)
- [ ] **Change `applicationId`** in `app/build.gradle.kts` to your own unique id. It can never be changed after upload. `com.example.*` is rejected.
- [ ] **Host `privacy.html`** (GitHub Pages is free), fill in the date, your name and a real email, then put the real address in `PRIVACY_URL` in `MainActivity.kt`
      and in the Play Console. Reviewers open this link.
- [ ] **Build a signed release bundle (.aab)**. The current workflow builds only a debug APK, which Play does not accept. Create an upload key and add it as repository secrets.
- [ ] **Data safety form**: declare that the text the user selects is sent to a third-party service (MyMemory) for the translation feature, in transit over HTTPS,
      and that nothing else is collected. Answer what is true; it must match the privacy page.
- [ ] **Content rating** questionnaire and **target audience** (not for children).
- [ ] **Assistant declaration**: the app registers as a digital assistant. Explain in the store description that it receives a screenshot only when invoked.
- [ ] **Test on real devices** (a Samsung and a Pixel at least): assistant gesture, Share from Gallery, Translate with no internet, collapsing the sheet.

## Translation service: decide before publishing
- The app uses **MyMemory's free anonymous API** (about 5,000 characters per day per user, from memory). Read MyMemory's current terms of use for
  commercial and app use. If they do not clearly allow it, or the limit is too low, switch to the official Google Cloud Translation API (paid, key kept on a server you control) or
  go back to on-device ML Kit translation (free, no limit, but downloads language packs and has no Nepali).
- Never ship Google's unofficial `translate_a/single?client=gtx` endpoint. It breaks Google's terms. This project does not use it.

## Names, branding, content
- [ ] Do not use **Google, Lens, Gemini, Samsung** and other trademarks in the app name, icon or store title. Don't write "Google Lens alternative" in the listing in a way that implies affiliation.
- [ ] Use your own icon and screenshots. Don't show other people's private content in screenshots.
- [ ] Text recognition uses ML Kit (bundled, offline). Keep its terms and the notices of other libraries (androidx, kotlinx-coroutines: Apache 2.0) available, for example on an About screen.

## Microsoft Store
- The Store does **not accept Android APKs**; Windows needs its own app, packaged as **MSIX**.
- Same privacy-policy URL, an age rating (IARC questionnaire), and an accurate description of the network use.
- A Windows build must follow the Store certification policies. In particular, don't read the screen continuously: capture only on a user action (hotkey or button).
- Windows OCR options: the built-in Windows OCR (offline, languages depend on installed Windows language packs) or Tesseract (Apache 2.0; ship the Hindi/Nepali/English traineddata files and include its licence).
