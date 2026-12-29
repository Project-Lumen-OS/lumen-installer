# How Lumen OS Live works

The app (package `org.lumen.installer`, formerly Lumen Installer) runs on the projector's own system as an ordinary app. It starts Lumen OS once from the storage of the projector and leaves the installed system as it is. Installing for good happens inside Lumen OS Live, with the app `apps/live-installer` of [lumen-os](https://github.com/Project-Lumen-OS/lumen-os).

One rule shapes everything: **the app knows no model and no maker.** What it needs to know is in a signed catalog. A new model or a new build is a new catalog, not a new app, and a test fails when a model code appears in the code, the script or the texts.

## The parts

| part | what it does |
|---|---|
| `src/org/lumen/installer/core` | the engine in plain Java without Android, the same classes that the tests run. `Engine` has the steps, `Catalog` and `Release` the signed lists, `AvbTail` the footer, `Root` the contract with the root script, `StockDump` the system info |
| `src/org/lumen/installer` | the Android side: `MainActivity` and `AboutActivity` (screens), `WorkService` (the worker), `AndroidHost` (what the engine asks the system), `NextReceiver` (the request after a restart), `ContribCard` (the Sparks card), `Look` and `TvFocus` (appearance, remote control) |
| `assets/lumen_installer.sh` | the root side: one job for each run. Its head describes every job and every answer |
| `src/org/lumen/about`, `contrib`, `download`, `icons`, `privacy`, `qr`, `report`, `snapshot`, `stats`, `assets/lumen_carry.sh` | shared with Lumen OS, copies: `COPIES.tsv` says of what and how to renew them |

## The steps

| step | what happens | what is written |
|---|---|---|
| Check | the catalog is downloaded again, the build for this model and system version is looked up, a root job reads what an app cannot see, the free space is compared with the plan | the app's state file |
| Download | the image over several connections at once, going on after a pause, a failure or a restart | the app's folder |
| Verify | the SHA-256 of the image against the catalog and against the signed `SHA256SUMS` of the release | nothing |
| Prepare | the AVB footer is made on the projector, as a file of its own | the app's folder |
| Start | after a confirmation: `cat image tail \| gsi_tool install`, then `gsi_tool enable --single-boot`, then a restart if the user wants it | `/data/gsi`, `/metadata/gsi` |

The start counts for one restart only. The restart after it is the projector's own system again, whatever happens in between. The trial has its own user data of 8 GiB, the user data of the projector stays untouched. Afterwards the app offers to start it again or to remove it.

**A newer build in place of an installed one.** The system alone is replaced (`gsi_tool create-partition`), so apps and settings stay. That needs a `gsi_tool` that can do it, user data of the size this app gives, the same model, a build that is not older, and room. If one of these is missing, the app says why, and removes the old one only after a yes.

**The request of Lumen OS Live.** Its update screen may leave `/metadata/lumen_live_next` and restart. `NextReceiver` looks for it at the start of the system, only when this app has installed a Lumen OS Live. The root job `next` reads and removes the file, and the app prepares the newer build if the signed catalog has it for this model. This way never erases anything.

## The catalog

`catalog-v3.json` and its `.sig` lie on the release [`index`](https://github.com/Project-Lumen-OS/lumen-installer/releases/tag/index) of this repository. `tools/devices/installer_catalog.py` of lumen-os makes them from the published releases and the descriptions of the models there. Older versions of the app read `catalog-v2.json` (1.0.4 to 1.0.14), `catalog.json` (1.0.3) and `devices.json` (1.0 to 1.0.2) from the same place.

A row of a model says

* which properties identify it (`match`), its maker, name and board, and where its system version stands,
* how to become root on that system (`root`): a service of the system that runs a command (`service`), or its own debugging over the network (`adb`),
* the system versions it takes, and on which of them Lumen OS Live may install for good. Refused versions come with their text,
* the certificates that sign its releases,
* its builds: the newest stable and the newest beta, each with version, address, size and SHA-256.

The app has one certificate in it, the one of the catalog (`assets/index/index.x509.pem`). `Catalog` refuses a file with a wrong signature, a wrong form, an address without HTTPS, or a serial that is lower than the one it keeps. Offline the kept copy counts, and the screen names its day. Unknown keys are ignored, so a newer catalog may say more.

The user chooses between Stable and Beta only when the catalog has both for this model and system version.

## What is checked before anything starts

1. The catalog by its signature.
2. `SHA256SUMS` of the release by the certificates of the model in the catalog. It must name the image with the SHA-256 of the catalog.
3. The size on the server, and the SHA-256 of the image after the download.
4. The model, the board, the boot state and the free space, by the app and once more by the root script right before it writes.

The app asks no API of GitHub, only files. So no limit of requests applies.

## The footer

The first stage of the start verifies the system image against a footer of its own. `AvbTail` makes the hash tree, the vbmeta block and the footer on the projector, with an RSA key that is new for every run and stored nowhere. An unlocked projector accepts an unknown key. The downloaded image is never changed: the footer is a second file, and the root script streams both. The tests compare the result byte by byte with `avbtool` of Android.

## The root script

The app writes `job.conf` (a job from a fixed list, a number used once, values of a small set of characters) beside the script and starts it the way the catalog says. The script reads the file and never executes it, checks everything again, and answers in `status.txt`: `LUMENINST_START`, `KV key=value`, `LOG text`, and at the end `LUMENINST_DONE` or `LUMENINST_FAIL` with a code. When something fails after the installation has begun, `gsi_tool wipe` removes the rest. The line of a failure keeps the code of `gsi_tool` and the last thing that it or the trial service said, and the app shows both.

A projector whose own system knows no `/metadata` runs the whole script in a room of its own, with other mounts (`lumen_jump.sh`). The trial service of its Android ends a few seconds after its last client, and the next one would start outside that room. So in the room every call of `gsi_tool` gets a new service first. After a failed installation the script looks there itself whether files are left, and the app says so. The next installation removes them first, so the check before it counts their room as free.

The shell of the projector is mksh with toybox, and some projectors have a 32 bit user space. So the script does not calculate with bytes, only with KiB, and the tests run it under `/bin/sh` and under mksh.

## Space

The plan on `/data`: the image and its footer, 8 GiB for the user data, the size of `super` when the system has Virtual A/B, what is still to be downloaded, and 512 MiB in reserve. About 13 to 15 GB together. After a successful installation the app deletes its download.

## Sending the system info

The user presses the button, nothing goes by itself. `StockDump` packs the read-only answers of the root script and, for a system version that the catalog does not know, the system's settings app without its pictures and large libraries. Serial numbers, addresses, networks, accounts, names and places are removed before it leaves the projector (`PropFilter`, `Scrubber`). Wi-Fi, accounts, keys, DRM and calibration are never read. The upload goes in parts and goes on where it stopped (`PartUpload`).

## What the app sends, and the two switches

* **Send anonymous statistics**, a row before the start, on unless the user turns it off. It decides one ping right before the restart into Lumen OS Live: the model, the version of Lumen OS and a code of four characters that is made from the serial number and cannot be turned back into it. The choice goes along: Lumen OS Live and the installed system start with it.
* **No contact with Lumen servers**, a setting of Lumen OS. When the app runs on Lumen OS or in Lumen OS Live and it is on, the app opens no connection at all, and the screen says why. The engine asks for it before every connection, also before each hop of a redirect. The projector's own system has no such setting.

## The Sparks card

It asks a server of the project what this projector can still contribute and shows the code of a contribution. `Shown.decide` decides in one place what the card shows. It is never in the way of an installation. `LI_CONTRIB=0 sh build.sh` builds the app without it.

## The screen

* English and Russian. Another language of the system gets the English screen as a whole. A language comes in only with every text.
* Short sentences, no technical words, no long dashes, no semicolons. A test asks for that.
* One task at a time (`ActionGate`): the first press takes the gate, and the button says what runs until the task ends. A pause and BACK stay possible during a download.
* Everything works with the arrows, OK and BACK of a remote control.

## Tests

`test/run.sh` starts everything. `LiTests` runs the engine with the real root script on a made-up projector (`FakeProjector`: a folder with stand-ins for `getprop`, `gsi_tool`, `df` and others) against a made-up GitHub (`fake_github.py`: redirects, parts, broken connections, wrong files). `FakeAdbd` is the other way to root. `test/mutate.py` breaks one line at a time and asks whether the tests notice it.

`test/emu` is for an Android emulator, by hand: `build_demo.sh` builds the app with a made-up root side, to look at the screens, and `dump_emu.sh` runs the job `dump` of the root script on a real Android shell.

What only a projector can show: the start itself, the way to root, and how the screens look on the wall. Say in a pull request on which projector you have tried it.
