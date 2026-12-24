# Lumen OS Live

An app for XGIMI projectors that brings [Lumen OS](https://github.com/Project-Lumen-OS/lumen-os) to the projector
over the network, without a computer and without a USB cable. It reads the projector's model and looks it up in the signed list of Lumen OS builds. If a build
for that model is published, the app offers it: the stable version, or the newest beta if you choose Beta. Every file is checked against its signature on the
projector before it is used. You can try Lumen OS first in Lumen OS Live: the XGIMI system and your files stay as they are.

Lumen OS always downloads over the projector's own internet connection, Wi-Fi or Ethernet. This app is the only
way to install it. The XGIMI Play 6 is the one exception: it still installs with a computer, see its
[guide](https://github.com/Project-Lumen-OS/lumen-os/blob/main/docs/install/computer-install/en.md).

[Русская версия](README.ru.md)

## Supported projectors

<!-- models:installer:begin -->
| Projector | Model code | What Lumen OS Live offers |
|---|---|---|
| XGIMI Z9X | G0082 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI Z9X Flagship | G0118 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI Z9X HB | G0130, G0148 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 | G0087 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Plus | G0063 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Plus Highlight | G0079 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Plus New | G0086 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Pro | G0088 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Pro Master | G0077 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Pro Max Highlight | G0089 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Ultra | G0067 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI RS 20 Ultra Master | G0078 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI T10 | G0070 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI TITAN Noir | H0061 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI TITAN Noir Max | H0063 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI TITAN Noir Pro | H0062 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI X50 Ultra | G0111 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI X50 Ultra Max | G0100 | Lumen OS Live, Install Lumen OS permanently |
| XGIMI Play 6 | G0058 | With a computer, not with Lumen OS Live |
| XGIMI AURA 3 Max | G0104 | Lumen OS Live only |
| XGIMI MIRA 4K | G0109 | Lumen OS Live only |
| XGIMI MIRA 4K Pro | G0110 | Lumen OS Live only |
| XGIMI RS30 Pro | G0125 | Lumen OS Live only |
| XGIMI RS30 Pro Flagship | G0171 | Lumen OS Live only |
| XGIMI RS30 Pro Max | G0124 | Lumen OS Live only |
| XGIMI RS30 Ultra | G0114 | Lumen OS Live only |
| XGIMI RS30 Ultra Flagship | G0169 | Lumen OS Live only |
| XGIMI RS30 Ultra Highlight | G0170 | Lumen OS Live only |
| XGIMI RS30 Ultra Max | G0115 | Lumen OS Live only |
| XGIMI RS30 Ultra Max Flagship | G0155 | Lumen OS Live only |
<!-- models:end -->

## Install the app

1. Download the Lumen OS Live file that ends in `.apk1` from the [latest release](https://github.com/Project-Lumen-OS/lumen-installer/releases/latest)
   and copy it to a USB stick (FAT32 or exFAT). The stick only carries the app.
2. Plug the stick into the projector, open the file in the XGIMI file manager and confirm.
3. Connect the projector to the internet, open Lumen OS Live and follow the screen.

The app updates over any earlier Lumen OS Live. Which projectors and firmware versions get Lumen OS is decided by
the signed list of builds on the [index release](https://github.com/Project-Lumen-OS/lumen-installer/releases/tag/index),
made from the published [Lumen OS releases](https://github.com/Project-Lumen-OS/lumen-os/releases), not by the app.
When a build for a new projector is published, the same app offers it. A projector without a build is not touched.

## A newer Lumen OS Live

When a newer build is out, Prepare the new Lumen OS Live puts it in place of the installed one, and your apps and
settings in Lumen OS Live stay. When they cannot stay this time, the app says why before it starts and removes the old
Lumen OS Live only after you agree. If the update screen inside Lumen OS Live offers Restart and reinstall, the
projector restarts and this app prepares the newer build right away.

## For developers

Everything the app is made of is in this repository. [docs/DESIGN.md](docs/DESIGN.md) explains how it works.

You need Linux, a JDK 21 and an Android SDK with platform 34 and build tools 36.0.0. On Ubuntu:

```sh
sudo apt install openjdk-21-jdk-headless python3 openssl curl zip unzip perl erofs-utils mksh
export ANDROID_HOME=$HOME/android-sdk        # with cmdline-tools/latest in it
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;36.0.0"
```

```sh
./gradlew assemble    # the app without a signature: build/LumenInstaller-unsigned.apk
./gradlew check       # the tests on this computer, no projector needed
./gradlew mutants     # breaks the code on purpose and asks whether the tests see it, for changes of the engine
```

The first run downloads Gradle, the font Onest and a test tool of Android, each checked by its SHA-256.

A projector installs only a signed app. Make a key once and build with it:

```sh
mkdir -p ~/lumen-test-key
openssl req -new -x509 -newkey rsa:3072 -nodes -keyout ~/lumen-test-key/key.pem -days 10000 -subj "/CN=My build" -out ~/lumen-test-key/installerkey.x509.pem
openssl pkcs8 -topk8 -nocrypt -in ~/lumen-test-key/key.pem -outform DER -out ~/lumen-test-key/installerkey.pk8
LI_ANY_KEY=1 LI_KEY_DIR=~/lumen-test-key sh build.sh      # build/LumenInstaller.apk
```

Your build cannot update the official app, which has the key of the project. Remove the official one first.

| place | what is there |
|---|---|
| `src/org/lumen/installer/core` | the engine in plain Java |
| `src/org/lumen/installer` | the screens and the Android side |
| `assets/lumen_installer.sh` | what runs as root |
| `res` | the texts in English and Russian, the pictures |
| `test` | the tests and their data |
| `tools` | the tools of the build, the release and the checks |

Some files are copies of [lumen-os](https://github.com/Project-Lumen-OS/lumen-os), which owns them. [COPIES.tsv](COPIES.tsv) names each one and how to renew it. Change them there first.

Which projectors get which build is not decided here. The signed list is made in lumen-os by `tools/devices/installer_catalog.py` from the descriptions of the models.

Bugs and wishes go to the [issues](https://github.com/Project-Lumen-OS/lumen-installer/issues), changes come as pull requests. The [rules of lumen-os](https://github.com/Project-Lumen-OS/lumen-os/blob/main/CONTRIBUTING.md) for commits, texts and what never goes into a repository count here too.

A release is made by a maintainer: the version in `AndroidManifest.xml`, `sh build.sh` with the key of the project in a fresh clone, then `sh tools/release.sh publish APK NOTES`.

## License

<!-- licence:begin -->
Lumen Installer is the work of Kamal Muradov. Its own code is under the [PolyForm Noncommercial License 1.0.0](LICENSE). In plain words:

- You may use it for free at home, for study, as a hobby and in non-profit organisations such as schools and
  charities.
- You may read the source code and learn from it.
- You may share the official builds unchanged, together with the licence and the [NOTICE](NOTICE).
- You may not use it for anything commercial: no selling it, no paid installation, no use in a business, no paid
  add-ons or services built on it.

This licence covers the whole repository, its earlier versions included. Copies obtained under the Apache License
2.0 before 26 November 2026 keep the rights that licence gave.

Parts written by other people keep their own licences (Apache 2.0 for the Material Symbols icons): [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The name and the logo: [TRADEMARKS.md](TRADEMARKS.md).

This is a short summary. The licence text in [LICENSE](LICENSE) is what counts.
<!-- licence:end -->
