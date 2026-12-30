# Static APK Signing Keystore

`iui-static.p12` is a committed **PKCS12** keystore used by both CI and Release builds so every APK artifact built on GitHub Actions shares the exact same signature and can overwrite-install directly on test devices.

- **File**: `signing/iui-static.p12`
- **Format**: `PKCS12` (`storeType = "PKCS12"`)
- **Alias**: `iui-static`
- **Store / Key Password**: `iui-static-2026`
- **Validity**: 30 years (RSA-2048, SHA-256 self-signed X.509)

Generated locally without installing Java/JDK using `uv run --with cryptography`.

## Inspect via JDK `keytool` (on CI or if JDK is available)

```bash
keytool -list -v -storetype PKCS12 -keystore signing/iui-static.p12 -storepass iui-static-2026
```
