# EyesOn Input

Android preview app for the EyesOn Wi-Fi camera input. Enter a camera server URL, such as `http://192.168.1.20:8765`, and select **Connect**. The app requests `GET /frame.jpg`, decodes the latest JPEG, and displays the frame ID and receive interval. The Mac camera bridge and the ESP32-S3 camera firmware use the same HTTP frame contract.

Camera episodes are written by a background disk worker to the app's `files/episodes/`
directory. It retains up to 1,000 inactive episodes, in addition to the current
capture's active episodes. Older records stay searchable on disk through the existing
JPEG and JSON format. At most 16 updates are queued in memory. Pending updates for
the same episode are coalesced, and closing updates have priority if the queue fills.

The MINI-V manifest checks this repository out at `packages/apps/EyesOnInput` on `lineage-23.2`. The Xiaomi 13 (`lineage_fuxi`) product includes the `EyesOnInput` Soong module in `/system/app`. The app uses the public Android SDK and requests `INTERNET` for the user-selected local HTTP camera source.

In a synced MINI-V Android tree, build the module with `m EyesOnInput` after selecting the `lineage_fuxi` target. On a ROM that includes it, verify the installation with `adb shell pm path org.eyeson.inputbridge` and open **EyesOn Input** from the launcher.
