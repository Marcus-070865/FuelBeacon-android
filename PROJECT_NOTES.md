# FuelBeacon Project Notes
* **Package ID:** `com.beacon.fuelbeacon`
* **Current Version:** `1.4` (`versionCode = 48`)
* **Keystore:** `screenpulse-permanent.jks`
* **KEY_ALIAS:** `release`
* **KEY_PASSWORD:** `screenpulse123`
* **Stripe Verification:** `screenpulse-verify.marksmobile.workers.dev`
* **SHA-256 Workflow Note:** `.github/workflows/build-apk.yml` uses `git init --object-format=sha256` and `git fetch --depth=1 origin main` to match the repository's SHA-256 object format.
