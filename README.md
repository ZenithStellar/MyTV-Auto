# MyTV-Auto

**MyTV IPTV AA** — fork penuh MyTV IPTV (astro-iptv) dengan **Android Auto media
source** terbina dalam. Dua-dua dalam satu app:

- **Fon**: UI MyTV IPTV biasa (video penuh, playlist, portal, ClearKey)
- **Kereta**: "MyTV IPTV AA" muncul dalam Android Auto — browse group/channel
  dari PlaylistCache, main **audio** (polisi AA; video atas headunit bukan
  scope media source)

Install bersebelahan MyTV IPTV biasa (applicationId `my.astro.iptv.auto`).
Playlist cache dikongsi bila URL playlist sama.

## Fail penting

- `AutoMediaService.java` — MediaLibraryService untuk AA (browse + playback,
  per-channel UA, ClearKey melalui ClearKeyServer lokal)
- `PlaylistCache.java` — sumber data AA (dikalikan oleh UI fon)
- CI: `.github/workflows/build-apk.yml` (Gradle 8.7, AGP 8.4.2, assembleDebug)
