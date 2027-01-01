# JabberX — an XMPP client for Android

JabberX works with any XMPP server and doesn't need Google services: a connection of its own delivers messages and notifications. It's under development.

**Download:** [Releases](https://github.com/steftim/Jabber-X/releases). `arm64-v8a` is for Android 13 and newer; `lollipop-armeabi-v7a` is for Android 5 and newer, on 32-bit and most 64-bit devices.

**Works now:** sign-in with JID and password, contacts (optionally listed as chats), private chats and groups (MUC), files, photos, voice messages, avatars, history of the server (MAM), several devices (Carbons), delivery and read marks, replies, edits, reactions, deletion for everyone, text formatting, UnifiedPush, chat folders, blocking, sign-in with channel binding and direct TLS, change of the password, choice of media quality, scheduled backups, notes about people, a list of downloads, and optional copies of deleted and edited messages. Encryption: OMEMO (on by default, with import of messages and keys from monocles chat and Conversations backups), experimental post-quantum OMEMO 2, and OpenPGP (XEP-0027). Audio and video calls with Dino, Conversations and monocles chat (Jingle); between different networks they need a server with STUN and TURN (XEP-0215).

The interface comes from the open source code of [TGX-Android/Telegram-X](https://github.com/TGX-Android/Telegram-X), modified since December 2026: TDLib and services of Google are replaced by the XMPP core in [`xmpp-core`](/xmpp-core), based on [Smack](https://github.com/igniterealtime/Smack). Several features were ported from [Homin](https://git.lagemeet.xyz/blxy/matrixx) by Blackflexxy and from moeGramX by Kira Roubin, both under GPL-3.0. JabberX isn't affiliated with Telegram or the authors of the original app.

## Build instructions

### Prerequisites

* Repository must be fetched via `git`
* **JDK** or **[Android Studio](https://developer.android.com/studio/)** (with compatible bundled JDK)
* At least **8GB** of RAM
* At least **7,32GB** of free disk space when cloning with `--shallow-submodules --depth=1`
* At least **2-5x** times more disk space for files generated during build process.

#### macOS

* [Homebrew](https://brew.sh)
* git with LFS: `$ brew install git git-lfs && git lfs install`
* JDK: `$ brew install openjdk@25`
* nasm, which assembles code for x86 and x86_64: `$ brew install nasm`
* [rustup](https://rustup.rs), then Rust of `version.rust` of `version.properties` with targets of Android: `$ scripts/setup-rust.sh`, which prints `rust.dir` for `local.properties`

#### Ubuntu

* git with LFS: `# apt install git git-lfs`
* Run `$ git lfs install` if you just installed `git-lfs`
* JDK: `# apt install openjdk-25-jdk`
* nasm, which assembles code for x86 and x86_64: `# apt install nasm`
* rustup, and gcc to link build scripts of Rust and to build the weights of Opus: `# apt install rustup gcc`, then Rust of `version.rust` of `version.properties` with targets of Android: `$ scripts/setup-rust.sh`, which prints `rust.dir` for `local.properties`. Run it again after a change of `version.rust`
* If multiple JDK versions are installed:<br/>`# update-java-alternatives --list`<br/>`# update-java-alternatives --set java-1.25.0-openjdk-amd64` (or other compatible version)

#### Windows

* [MSYS2](https://www.msys2.org/#installation) (**UCRT64** environment)
* Update packages: `pacman -Syu`
* Run `pacman -S --needed git mingw-w64-ucrt-x86_64-git-lfs mingw-w64-ucrt-x86_64-gcc perl make diffutils nasm`
* Run `git lfs install`
* Run `git config --global core.longpaths true`
* [rustup](https://rustup.rs), then Rust of `version.rust` of `version.properties` with targets of Android: `scripts/setup-rust.sh`, which prints `rust.dir` for `local.properties`
* Clone the repository
* Set `msys2.dir` in `local.properties` after cloning
* Note: you have to use `\\` or `/` as path separator in properties files

### Building

1. `$ git clone --recursive -b jabberx https://github.com/steftim/Jabber-X jabberx`
2. In case you forgot the `--recursive` flag, `cd` into `jabberx` directory and run: `$ git submodule update --init --recursive`
3. Copy `local.properties.sample` to `local.properties` and set `sdk.dir` and `rust.dir`
4. Open project via **[Android Studio](https://developer.android.com/studio/)** or build manually from the command line: `./gradlew assembleLatestDebug`
5. If build fails, follow the instructions provided in the error message.

### Commands

<details>
<summary>Reference of commands for building and maintenance</summary>

`-Pabi` limits native libraries to given ABIs, separated by commas: `arm64`, `arm32`, `x64` or `x86`. Without it, all ABIs are built. `Latest` in task names can be replaced with another flavor.

#### Building

Set up Android SDK, NDK and `local.properties`, on Windows in MSYS2:
```shell
scripts/setup.sh
```

Check that submodules and Git LFS files are fetched:
```shell
./gradlew :app:validateGitSetup
```

Build and install debug build on connected device:
```shell
./gradlew :app:installLatestDebug -Pabi=arm64
```

Build `legacy` flavor for Android 4.x, which requires older NDK:
```shell
./gradlew :app:assembleLegacyDebug -PuseLegacyNdk=true -Pabi=arm32
```

Build libvpx, FFmpeg and tlottie for all flavors and ABIs, add `-PuseLegacyNdk=true` for `legacy` flavor:
```shell
./gradlew :app:buildLibvpx
./gradlew :app:buildFfmpeg
./gradlew :app:buildTlottie
```

Builds of tlottie for `arm64-v8a` are optimized by the profile of its drawing, `app/jni/tlottie/arm64-v8a.profdata`, and in flavors with branch protection by `arm64-v8a-protected.profdata`, made for the host that builds releases. After updates of tlottie or Rust, builds warn that it doesn't match, and it's made again from animated stickers and emoji on a device of the ABI.

</details>

## License

`JabberX` is licensed under the terms of the GNU General Public License v3.0.

For more information, see [LICENSE](/LICENSE) file.

License of components and third-party dependencies it relies on might differ, check `LICENSE` file in the corresponding folder.

### Third-party dependencies

List of third-party components used in **JabberX** can be found [here](/docs/THIRDPARTY.md). Additionally you can check the specific commit of the third-party component used, for example, [here](/app/jni/thirdparty) and [here](/thirdparty).

## Contributions

Check out [pull request template](/docs/PULL_REQUEST_TEMPLATE.md), [code style](/docs/CODE_STYLE.md) and [guide for contributors](/docs/GUIDE.md) before creating the first pull request.
