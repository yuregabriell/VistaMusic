# VistaMusic Android updates

The mobile and TV interfaces check public GitHub releases at startup and on demand. The user approves downloading and installing. The updater verifies the release URL, APK size, package ID, higher version code and matching signing certificates before handing the APK to Android.

## Release signing (required)
Use the original APK signing keystore if it is available. If the original debug keystore was ephemeral and lost, Android cannot replace that installation with an APK signed using a different key. Do not instruct users to uninstall before they have a way to export or otherwise preserve local data.

Configure the following encrypted repository Actions secrets in Settings > Secrets and variables > Actions:

- VM_KEYSTORE_BASE64: base64-encoded permanent private keystore
- VM_KEYSTORE_PASSWORD: keystore password
- VM_KEY_ALIAS: alias
- VM_KEY_PASSWORD: private key password

Never commit private keys, passwords or base64 keystore material. Back up the key securely offline. Use the same key for all future releases. If a new key is unavoidable, the first migration from an incompatible historical APK must be handled separately; there is no safe way for an in-app updater to bypass Android signature checks.

Pull requests build test APKs using the runner's debug key. Those APKs are not published as upgrades. Public releases are signed with the permanent key and must pass startup smoke tests. Future release tags and asset names must match the app version (e.g. v0.18.2 and VistaMusic-v0.18.2-debug.apk), and the version code must increase.

## Manual acceptance checks
1. Install a release signed with the permanent key, with playlists and favorites present.
2. Publish a higher test release signed with the same key.
3. Launch both interfaces, verify the update prompt, dismiss it and check manually.
4. Download the update, grant Android installation permission if required, and confirm installation.
5. Confirm that local data survives and the displayed version changes.
6. Verify that a different-key or lower-version APK is rejected. Test offline startup and interrupted downloads.

The current automated smoke test covers launching both activities, not a complete upgrade between two releases.
