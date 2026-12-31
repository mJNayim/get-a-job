# Release Signing Configuration

Production release packaging tasks (`assembleRelease`, `bundleRelease`, `packageRelease`, `signReleaseBundle`) require explicit signing configuration and never silently fall back to the Android debug keystore.

## Setup

Create a gitignored `keystore.properties` file in the project root (never commit or share it):

```properties
storeFile=/absolute/path/to/your-release.jks
storePassword=CHANGE_ME
keyAlias=CHANGE_ME
keyPassword=CHANGE_ME
```

All four keys are validated at Gradle configuration time when `keystore.properties` is present.

## OAuth Compatibility

If you build your own signed APK and want to use optional Google Drive integration, register your APK's package name (`com.getajob.tracker`) and signing certificate SHA-1 in your own Google Cloud Console Android OAuth client with the Google Drive API enabled.
