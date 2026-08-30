# 2.5D Studio — Android

Turns a photo into an interactive 2.5D scene. All AI runs **on the device**:
the depth model and the WebAssembly runtime are packed inside the APK, and the
app does not request the `INTERNET` permission at all.

---

## Build the APK without installing anything

You do not need Android Studio, a laptop, or any tools. GitHub builds it.

1. **Upload this folder to a new GitHub repository**
   (github.com → *New repository* → *uploading an existing file* → drag
   everything in). Keep the folder structure exactly as it is.
2. Go to the **Actions** tab. If prompted, click *I understand my workflows,
   go ahead and enable them*.
3. Choose **Build Android app** → **Run workflow**.
4. Wait roughly 5–10 minutes.
5. Open the finished run and download **25D-Studio-debug-apk** from the
   *Artifacts* section at the bottom.
6. Unzip it, copy the `.apk` to your phone and install it (you will need to
   allow "install from unknown sources").

That debug APK is fully functional — it is only signed with a throwaway key,
so it cannot be published to Google Play, but it installs and runs fine.

---

## Building a release for Google Play

To get a `.aab` you can upload to Play, add four repository secrets:
**Settings → Secrets and variables → Actions → New repository secret**

| Secret name | What to put in it |
|---|---|
| `KEYSTORE_B64` | your keystore file, base64-encoded (see below) |
| `KEYSTORE_PASSWORD` | the keystore password |
| `KEY_ALIAS` | the key alias |
| `KEY_PASSWORD` | the key password |

To base64 your keystore on a computer:

```bash
base64 -w0 signing.keystore > keystore.txt     # Linux
base64 -i signing.keystore | tr -d '\n' > keystore.txt   # macOS
```

Paste the contents of `keystore.txt` as the `KEYSTORE_B64` secret.

Once those exist, the workflow also produces **25D-Studio-release**
containing the signed `.aab` and `.apk`.

> **Use the same keystore you used for any previously published version.**
> Google Play locks a listing to its signing key permanently. If you lose the
> keystore or its passwords you can never update that app again.

---

## Important: the package ID

`app/build.gradle` sets:

```
applicationId "com.studio25d.app"
```

If you already published this app to Play under a different package ID, change
this line to match, otherwise Play treats it as a brand-new app. If you have
never published, leave it alone.

---

## Where the AI model comes from

The depth model (~27 MB) and the wasm runtime (~21 MB) are **not** stored in
this repo — GitHub's web uploader refuses files over 25 MB. Instead
`scripts/fetch-assets.sh` downloads them during the build and they are packed
into the APK. The finished app is still completely offline; only the *build*
touches the network.

Sources:
- `onnx-community/depth-anything-v2-small` (Apache-2.0) from Hugging Face
- `@huggingface/transformers@3.8.0` wasm binary from jsDelivr

The script checks sizes and prints a warning if the checksums have drifted
from the pinned versions, and the Gradle build fails outright if either file
is missing or truncated — so you cannot accidentally ship an APK whose AI
does not work.

---

## Project layout

```
app/src/main/assets/www/    the entire web app (do not edit by hand)
app/src/main/java/...       MainActivity.java — the WebView host
app/src/main/res/           icons, dark theme, dark launch screen
scripts/fetch-assets.sh     downloads the two large binaries
.github/workflows/build.yml the CI build
```

### Notes on the WebView host

- Assets are served over `https://appassets.androidplatform.net/`, not
  `file://`, so the page is a **secure context** — WebAssembly, ES modules and
  IndexedDB all require that.
- A custom MIME map sets `.wasm → application/wasm` and `.mjs → text/javascript`.
  Android guesses both wrongly, which silently breaks the AI.
- `<a download>` with blob URLs does not download inside a WebView, so a small
  JS shim passes the bytes to Java, which writes them to the Downloads folder.
- `navigator.wakeLock` is polyfilled to `KEEP_SCREEN_ON` so long batch jobs do
  not stall when the screen sleeps.

## Testing checklist

- App opens on a dark splash screen
- **Create 2.5D** on a photo produces a 3D result
- The camera button opens the camera
- **Everything above still works in airplane mode**
