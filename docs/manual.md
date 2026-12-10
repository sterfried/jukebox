# jukebox

A USB host Android app for switching an M-VAVE FM-1 between named records. Each record has an independent history of complete 1 MiB flash snapshots. The phone holds the library. The instrument runs the selected firmware.

## First connection

Use an Android 13 or newer phone with USB host and MIDI support and a data-capable USB cable. Open jukebox and connect one FM-1 running in normal instrument mode. On first launch, jukebox prepares `Downloads/jukebox`. Tap **proceed**, then **Use this folder** and **Allow** in Android’s folder picker. If the picker opens elsewhere, select **Downloads → jukebox**. Existing installations keep their configured library. Settings can change this location. Choosing another folder opens that library. Existing files stay where they are.

Tap your device profile or **+ new device**, enter a name, and select the old Puya or new UC25HQ80 chip. The app checks the FM-1 MIDI identity before showing the picker. On its first transfer it binds the profile to the physical flash UID and checks the chip. Subsequent writes require that same UID. Android may ask for USB access again when the FM-1 enters download mode.

## Manual download mode

A record switch waits up to five seconds for the FM-1 to enter download mode automatically. If the manual prompt appears, put the FM-1 in download mode and tap **proceed**, or tap **cancel** to stop. The manual prompt stays open until you choose. On an FM-1 with m-bootloader, hold REC while powering on. A different unit prompts you to reconnect the selected one. Pairing an unbound profile after a manual transition requires confirmation.

When one instrument is already attached in download mode, jukebox automatically starts a temporary RAM loader and reads flash to verify the FM-1, its chip, and its physical UID. The usual device picker opens, with the paired profile marked **connected**. Tap it to see its records. For a new unit, pair a compatible unbound profile or create one. Opening the library writes no device flash. A verified full-image match to a record's latest backup can show **on device**. The recovery library keeps its verified USB connection open. Selecting a target rechecks the attachment and reads the physical UID on that same connection and takes the usual double-read backup before writing. Firmware-only operations still require a supported flash layout and bootloader.

## Catalog identity and USB access

A unique full product ID can supply a display title from the bundled Firmware Hub metadata or the most recent successful catalog refresh. Shared IDs and short family codes remain unresolved by catalog lookup. The package fingerprint and live editor label remain independent sources of identification. USB attach handling includes the recovery interface so Android can remember the user's choice of jukebox on phones that offer a default handler.

## Firmware recognition

When a restored record has only a raw product ID, jukebox checks it again on the next outgoing backup. The same recognition rules apply to every firmware. For a saved raw-ID backup, jukebox verifies the backup and matches the application bytes against valid FWSC packages in the shared firmware folder. A unique package supplies its saved release title or its local filename. Multiple distinct matching packages leave the ID unresolved. Displaying a recognized title in the library preserves the original backup and sidecar.

## Firmware labels

Before entering recovery, jukebox uses FM-1 Backup & Restore’s read-only MIDI label queries for SHRUB and Felucca-compatible editor ports, including JIANT. An outgoing backup can carry the editor label in its filename and JSON. The raw update identity is retained for reconnecting. If the firmware gives no label, jukebox uses a known record title, a matching offline package, or the raw identity. Recognition requires no internet. Previously saved files retain their original names and metadata.

## Reconnecting and list order

The transfer finishes after flash verification and restart. jukebox releases the recovery connection, then looks for the returning instrument over MIDI. PERF-1 reports its family to the standard identity query and its full version to an extended query. Stock firmware can use its standard reply. A prompt return with a matching identity reopens the selected profile. A late return opens the device picker. The “on device” label uses the selected profile’s last verified record and the running firmware identity. Full flash contents and physical UID are checked again before switching.

Device and record creation appear first. Profiles follow in last-selected order. The current record leads the record list, followed by the most recently loaded records. For older records without a usage timestamp, jukebox uses the latest backup time. Older profiles without selection history start in alphabetical order.

[PERF-1 v1.1.0 MIDI handshake](https://github.com/deamonSLINKY/PERF-1/blob/v1.1.0/firmware/src/ota.c)

## Switching records

- **+ new record** opens the online/offline catalog. Choose a firmware, version, and record name. The first switch automatically captures the existing setup under the detected firmware name when available. **visit website** opens the firmware project site.
- **+ new record → from file** opens the Android file picker. Select an FM-1 FWSC to install and cache in the shared firmware folder, or a full 1 MiB BIN to import a saved setup from any unit. The BIN needs no JSON sidecar. jukebox backs up the selected physical unit, keeps its bootloader and factory sector, preserves declared pairing and calibration areas, and stores the verified installed image under the destination record. If the incoming layout cannot retain an existing pairing or calibration area, the import stops before writing.
- Tap a record, then **proceed**, to load its latest complete backup. For the record marked **on device**, **proceed** saves a verified backup and restarts into the same firmware without writing flash. Every outgoing capture gets a new timestamp. After verifying the new BIN and JSON, jukebox removes the preceding backup pair in that record if it belongs to the same unit and its full image is byte-identical. A single changed byte keeps both snapshots. A different application fingerprint is captured separately if the instrument was reflashed elsewhere.
- **⋯ → backup history** loads a particular saved state. **rename** renames the folder. **delete record** confirms before deleting the record directory and its contents.
- **⋯ → update firmware** on the current record selects a release from the same known family. The flasher requires a matching recognized storage map and retains bytes outside the application region. Project interpretation after boot depends on the target firmware.
- A new record starts from the package with omitted firmware-owned storage initialized to the erased state. The write excludes the bootloader and factory sector, and retains recognized pairing and calibration regions at matching locations. A record restore likewise keeps the instrument's current bootloader and factory sector.

## Optional m-bootloader installation

After connecting an FM-1 and selecting its profile, open **settings → install m-bootloader**. Confirm the named device to save a verified full backup, install the bundled m-bootloader 2.4, verify it, and restart into the existing firmware. The standalone installer is offered for recognized stock V15 or V16 bootloaders on the supported FM-1 chips. A unit that already has m-bootloader skips installation.

During a firmware switch, jukebox may also offer m-bootloader on an eligible stock unit. **ignore** skips the offer once. **ignore always** suppresses future offers for that physical FM-1. Keep the device powered and connected while a bootloader write is in progress.

## Storage and interoperability

```text
jukebox/
  firmware/                        shared .fwsc packages
  records/
    Pink/
      device.json                  manually selected chip
      unit.json                    bound physical unit ID
      Live set/
        record.json                stable identity across renames
        <firmware>_<timestamp>.bin
        <firmware>_<timestamp>.json
```

The BIN is raw flash in device order. Keep it alongside the matching JSON when copying to another tool. The sidecar uses M-Flasher field names, including the full-image SHA-256, unit ID, chip key and JEDEC ID, plus jukebox capture time and firmware family. This format was checked against M-Flasher source and a local M-Flasher+ 1.0.3 sidecar. Physical restore interoperability still needs testing. M-Flasher+ backups with these fields can be placed in a record folder.

The app discovers moved record folders and manually added packages on opening the corresponding library. Keep **record.json** when renaming or moving a record. Device icons and album art are saved in **device.json** and **record.json**. If you’re upgrading, open jukebox after installing the update to migrate existing artwork choices before uninstalling. A file's recorded device identity still applies after moving it. Removing a record leaves all shared firmware in place.

The Firmware Hub catalog refreshes daily or when refresh is tapped. Jukebox checks packages against the release digest. If the GitHub asset is missing or unavailable, jukebox tries the Hub’s direct package for the exact version. For indexed GitHub release assets, **previous versions** finds matching filenames with published SHA-256 digests. History and offline duplicates are grouped by package hash. Some builds are distributed through maker-specific installers. These can be imported by placing a standalone .fwsc in the firmware folder. An unknown chip-support label requires explicit selection. Without a network connection, downloaded packages and existing records work locally.

## Transfer behavior

The USB session reads flash twice, compares both reads, writes the backup pair through the selected folder provider, flushes and rereads the files, then authorizes a bounded sector plan. Before the first erase, the writer checks the current image again. It reads back each changed sector and compares the final full image to the planned target. It then requests a restart and checks the MIDI identity. A foreground transfer service keeps the operation running while the screen is off.

An interrupted write leaves the outgoing verified files in place. The operation never silently resumes against a reconnected device. If the instrument can boot, reconnect and select its profile again. If the unit cannot start, use M-Flasher or M-Flasher+ with the saved BIN/JSON pair and the instrument's supported recovery route. Some custom firmware cannot enter download mode or identify itself over MIDI. Such units require a supported recovery route before jukebox can manage them. Bench validation on both physical chip generations remains outstanding.

## SMK-37

An SMK-37 (Pro, Elite or MKE-P37) is read in download mode (with m-bootloader: hold SEQ REC while switching it on). jukebox knows it is an SMK-37 by its calibration record at `0xC1224`, m-bootloader's calibration copy at `0xFF000`, an SMK-37 m-bootloader, its own flash part `EB 60 14`, or SMK-37 firmware. The flash part alone never decides: SMK-37s also use the FM-1's parts. Each read is done twice and saved as `smk37/smk37-<time>-<sha>.bin` with a `.txt` report.

SMK-37 profiles live in `records/` like the FM-1's, with `"board": "smk37"` in `device.json`. They're listed from download mode only. A record's saves are whole flash images.

A write plan never changes the boot head (`0x0000-0x4000`), BTIF and USRTRIM (`0xC0000-0xC2000`), USR (`0xF4000-0xFE000`) or the last sectors (`0xFE000-0x100000`). An install writes the app area (`0x4000-0x9D000`) from a package for the keyboard's model and keeps settings and presets: stock firmware erases calibration when it finds the presets area blank. A restore writes everything else from that same unit's own save. Before writing, jukebox checks that the flash still matches what it read. It reads back every sector, then the whole chip.

## Building

Use JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Open this directory in Android Studio, or run the included Gradle wrapper with the SDK configured.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

The optional published-firmware fixture tests use the directory named by `JUKEBOX_FIXTURES`. The included fixture script fetches and checksums stock V15, stock V16, and Felucca 1.8.4. jukebox bundles m-bootloader 2.4 and a temporary RAM loader. User flash images and full firmware packages are fetched or imported separately.

The Android activity is in Jukebox.kt. Shelf.kt manages portable files, Catalog.kt handles discovery and caching, Switch.kt owns transfer state, and the remaining engine files implement the protocol and flash verification. Upstream source revision references and license texts are in [notices/](../notices/).

## Device profiles and USB diagnostics

Use the ⋯ beside a device to edit its name and selected flash chip. Renaming moves the device folder together with its records and unit binding. The delete confirmation removes the entire selected profile folder, including any manually added files inside it. The firmware collection is shared.

After a transfer failure, open settings → USB diagnostics → copy. The most recent failure report is saved locally across app restarts. For a failed USB command it includes the opcode, previous successful opcode, stage, elapsed time and endpoint information. A missing status reply also includes the actual lengths Android returned during the data and status phases.

## Android recovery connection

For a normal FM-1 identified and rebooted by jukebox, the app now follows FM-1 Backup & Restore’s Android startup sequence. It confirms the ROM inquiry, opens a fresh USB handle, uploads a hash-checked RAM loader, sends one jump, closes the handle and independently verifies the loader on reconnection. Firmware-owned flash is untouched during startup. A lost jump reply does not cause a second upload. The post-jump checks include loader identity, NOR type, size, JEDEC, a 256-byte read, chip key and physical UID. Failed BOT transactions invalidate the handle. jukebox keeps its UID-capable m-bootloader RAM binary and matching reset routine. Manual entry also checks the recovery inquiry, physical unit and flash layout.
