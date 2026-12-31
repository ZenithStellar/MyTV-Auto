# MyTV-Auto

MyTV IPTV untuk **Android Auto** — projek berasingan dari MyTV IPTV (phone).
App ni ialah **media app** (MediaLibraryService, media3-session): muncul dalam
Android Auto sebagai media source, browse playlist ikut group, dan main channel.

## Apa yang ada sekarang

- Browse tree: root → group → channel (playlist `mytviptv.m3u` default)
- Playback audio melalui ExoPlayer dengan per-channel **User-Agent**
- **ClearKey DRM**: key `KID:KEY` dari playlist dinormalisasi (hex/JWK/dict)
  dan dijawab oleh ClearKeyServer lokal (localhost HTTP, tiada network)
- Metadata AA (`com.google.android.gms.car.application` + automotive_app_desc)

## Had

- **Audio sahaja** dalam kereta (polisi AA untuk media source). Channel TV
  main bunyi; radio/SYOK main penuh. Untuk video atas headunit, guna Fermata.

## Build

GitHub Actions (`build-apk.yml`) bina APK release setiap push (Gradle 8.7,
AGP 8.4.2, JDK 17). Keystore debug dijana oleh CI bila tak wujud.

## Fail penting

- `MyTvAutoService.java` — MediaLibraryService + player + browse tree
- `PlaylistParser.java` — parser M3U (props sebelum/lepas EXTINF, ClearKey normalisasi)
- `ClearKey.java` / `ClearKeyServer.java` — DRM license tanpa network
