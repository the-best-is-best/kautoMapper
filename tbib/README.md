# TBIB - kautoMapper

Mapping annotations and a Kotlin Symbol Processing provider for generating model conversions.

This standalone Kotlin 2.4.21 build supplies JVM 21, Windows x64 (mingwX64), Linux x64/arm64 and macOS arm64 for the multiplatform runtime modules. Build-time processors and Gradle plugins remain JVM 21 only. Intel macOS consumers can use the JVM artifacts. The source packages use `org.github.tbib`. Existing platform targets in the parent project retain their original APIs.

## Build

Run `gradle build` from this directory with Gradle 9.5.1 and JDK 21. Gradle resolves dependencies from Maven Central and Google Maven.

## Modules

- [automapperAnnotations](packages/automapperAnnotations)
- [automapperProcessor](packages/automapperProcessor)

The code in this directory is available under the [MIT license](LICENSE).
