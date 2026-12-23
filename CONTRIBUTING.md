# Contributing to Mamimi

Branch from main and open a pull request against main. Before committing, check that
`git config user.email` matches a verified GitHub email or your GitHub noreply address.
Use your own identity and describe the change and how you checked it.

## Building and testing

Follow the [Android setup](README.md) and run `./gradlew :app:assembleDebug`.
The Android decoder is bundled. For JVM tests, build the host decoder with
`bash native/jxl/build-host.sh` and fetch the external 12 MP fixture from the
[credits](README.md#credits-and-licenses). Verify the listed SHA-256 and place it at
`app/src/test/resources/sample_expertraw_s24.dng`. Run `./gradlew :app:testDebugUnitTest`.
Additional camera tests require local fixtures described in [the processing notes](SONY_PROCESSING.md).

For processing changes, report the source format, settings, output dimensions and
comparison method. Distinguish device tests from host tests. Share only images you
can redistribute. Keep personal captures, signing keys and APKs out of Git.
