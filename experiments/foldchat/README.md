# FoldChat

A standalone Android app for testing Qwen4-35B-A3B at Unsloth IQ2_XXS. The app downloads the two shards, verifies them, and runs text chat on the device using the packaged ARM64 llama.cpp CPU backend.

## Try it

1. Install the signed [FoldChat APK](dist/FoldChat.apk) on an ARM64 phone running Android 11 or later.
2. Allow network access for the first install. Tap **Install** with at least 24 GB free. The model files total 23,396,782,368 bytes. The download runs in the foreground service and can continue with the screen off. **Pause** and **Resume** preserve partial files. After an interrupted connection or app restart, tap **Resume**.
3. When verification finishes, FoldChat loads the model if the app is open. Open the app or tap **Load** if the model is already installed. Type a message and tap **Send**. Replies stream locally. **Stop** interrupts a reply, **New chat** clears the conversation, and **Unload** releases the model.

The initial configuration uses one 2,048-token context, up to 384 output tokens per reply, four CPU threads, and reasoning effort set to off. The 11.52 GB embedding table is read on demand. The other shard is 11.88 GB. Runtime buffers and Android also use memory. The status line reports generated tokens per second including prompt processing. A long conversation can fill the context, at which point **New chat** starts fresh.

Chats stay in memory. Model files stay in private app storage and survive restarts. Clearing app storage removes them. The server uses a random loopback port and a per-launch bearer token. Text chat works offline once the weights are installed. Keep Android's network permission granted for the app's loopback connection.

## Build

On Linux with Python 3.11+, Java 17 or later, keytool, unzip, and llvm-strip or aarch64-linux-gnu-strip:

```sh
python3 scripts/build.py
```

The script checks SHA-256 digests of the downloaded toolchain archives, compiler, and official llama.cpp Android binary distribution. It compiles the Java interface, packages the required native libraries, signs the APK, and verifies the APK signature and alignment. The result is `build/FoldChat.apk`. A first build generates a local test signing key at `~/.config/foldchat/test.p12`. Preserve your key for updates to your own builds. To use an existing key with alias `foldchat`, set `FOLDCHAT_KEYSTORE` and `FOLDCHAT_KEYPASS`. An APK signed with a different key requires uninstalling the old app, which removes its model files.

## What was tested

The downloader passed tests for full installation, interrupted transfers, servers that ignore ranges, invalid range responses, and recovery from checksum failures. The packaged ARM64 backend was exercised under QEMU with Android system libraries and a small GGUF fixture. The chat client loaded the engine, streamed a first and follow-up reply, and unloaded it. Full-model performance on a physical Pixel 10 Pro Fold has not been measured.

To run the downloader checks with a JDK:

```sh
mkdir -p build/test-classes
javac -d build/test-classes src/dev/praxis/foldchat/ModelFiles.java tests/InstallerTest.java
java -cp build/test-classes dev.praxis.foldchat.InstallerTest
```

## Upstream

- [Pinned model distribution](https://huggingface.co/unsloth/Qwen4-35B-A3B-GGUF/tree/85a51187d937d87d799be9a10fa30732ee31432c/UD-IQ2_XXS)
- [llama.cpp Android runtime, build b12977](https://github.com/ggml-org/llama.cpp/releases/tag/b12977). Its MIT license is embedded in the APK.
