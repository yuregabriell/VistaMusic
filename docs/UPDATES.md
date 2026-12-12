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

## Central signing for v0.18.1

The existing VistaStream key is kept in its original repository secrets. The isolated workflow on Vista-Stream-TV branch feature/vistamusic-central-signing-0181 builds the exact reviewed VistaMusic app source a2d29c57859b6633a8ca20f3870a4e918a52b8c9 without signing secrets, then signs on a separate runner. The public transfer asset is a prerelease, never the latest VistaStream release. VistaMusic's main workflow retrieves it and checks the public certificate fingerprint, package and version before smoke testing and publication. Only the signed APK, not key material, crosses repositories.

For future versions, update the pinned source commit, version, transfer tag and matching VistaMusic workflow together, or configure a reusable signing workflow with a secure key. This version-specific workflow does not automatically sign arbitrary future commits. If the installed VistaMusic APK uses an old debug key, the Android installer may reject this release; do not uninstall without first preserving data.
