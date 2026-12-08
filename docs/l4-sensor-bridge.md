# L4 standard SensorManager bridge

`GuestLoader` rewrites DEX read from the pinned base/split descriptors, immediately before constructing the in-memory class loader. The original APK and each input buffer stay unchanged. The parent exports only the exact bridge class name and delegates other lookups to the existing framework/shared-library parent.

The scanner only checks whether a DEX can reference an owner. The rewriter matches complete owner, name, parameter and result descriptors, then visits actual code instructions. It replaces virtual calls in 35c and 3rc with their static counterparts and prepends the receiver type to the target prototype. Register count, operands and instruction widths stay the same at the redirected sites. `getDefaultSensor`, legacy listener overloads and unrelated instructions are not redirected.

If no site matches, the original buffer is reused. Otherwise dexlib2 interns the referenced identifiers, writes sorted ID tables, resolves changed indices and offsets, and regenerates SHA-1 followed by Adler32. The writer can promote an unrelated string instruction to jumbo if reindexing requires it. Standalone production DEX 035/037/038/039/040 are supported. Android 16's experimental DEX 041 container is reported and passed to ART unmodified. A rewrite that cannot fit the DEX ID limits fails before ART receives it.

The control property is `debug.container.sensor`, off by default. Mode 1 synthesizes accelerometer samples using the actual enumerated Sensor and the boot-time clock. Other sensors and invalid registrations still go to the original API. Samples are delivered individually, without simulating hardware batching. Turning the switch off cancels synthetic deliveries, and subsequent registrations go to the platform. It does not migrate an existing synthetic subscription to a hardware subscription. Each scheduled Runnable is its own generation, so unregistering and re-registering the same listener cannot re-enable pending work from the old registration.

## Verification

Local checks:

```sh
gradle :host:app:testDebugUnitTest --tests '*DexCallSiteRewriterTest'
bash scripts/selftest_media_hubs.sh
```

On an unlocked API 36 phone with a working accelerometer and user 0 active:

```sh
gradle :host:app:assembleDebug :guest:app:assembleMainappDebug
python3 scripts/verify_sensor_bridge.py <serial>
```

For the non-debuggable probe build on a test phone with root adbd already available:

```sh
gradle :host:app:assembleProbe :guest:app:assembleMainappDebug
python3 scripts/verify_sensor_bridge.py --probe <serial>
```

The device gate checks the actual rewrite receipt and same-process guest callbacks on both the default and a supplied Handler. It requires the expected synthetic sequence in mode 1, real samples without that sequence in mode 0, timestamp/clock-domain checks and no callbacks in the post-unregister window. It restores the prior property value and saves per-mode logs under `artifacts/`.
