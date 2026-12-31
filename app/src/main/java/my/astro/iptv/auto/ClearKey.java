package my.astro.iptv.auto;

import androidx.annotation.Nullable;

import java.util.Base64;

/**
 * ClearKey normaliser for IPTV M3U playlists — port of the working
 * Fermata2.0 {@code IptvParser.normaliseClearKey} (v126/v130) to Java.
 *
 * Playlists carry clearkeys in several shapes:
 * <pre>
 *   "kid:key"                                            32-hex each
 *   "kid:key"                                            base64url each (Kodi/ISA 19+)
 *   {"kid":"key"}                                        hex dict (Izzat Myfreeview)
 *   {kid:key}                                            hex dict WITHOUT quotes
 *   {"keys":[{"kty":"oct","k":..,"kid":..}]}             JWK set, base64url
 * </pre>
 * The canonical output is "kid:key" with both halves as 32 lowercase hex
 * chars — the only shape {@code ClearKeyDrmCallback} accepts.
 */
public final class ClearKey {

	private ClearKey() {
	}

	@Nullable
	public static String normalise(@Nullable String raw) {
		if (raw == null) return null;
		String s = raw.trim();
		if (s.isEmpty()) return null;

		// format 1: "kid:key" — hex or base64url
		int colon = s.indexOf(':');
		if ((colon > 0) && (s.charAt(0) != '{')) {
			String nk = keyPair(s.substring(0, colon).trim(), s.substring(colon + 1).trim());
			if (nk != null) return nk;
		}

		if (s.startsWith("{")) {
			// format 2: JWK set
			if (s.contains("\"keys\"")) {
				String kty = regexGroup(s, "\"kty\"\\s*:\\s*\"([^\"]+)\"");
				String k = regexGroup(s, "\"k\"\\s*:\\s*\"([^\"]+)\"");
				String kid = regexGroup(s, "\"kid\"\\s*:\\s*\"([^\"]+)\"");
				if ("oct".equalsIgnoreCase(kty) && (k != null) && (kid != null)) {
					return keyPair(kid, k);
				}
				return null;
			}
			// format 3: hex dict {"kid":"key"} or {kid:key} (no quotes)
			String p = regexPair(s, "\"?kid\"?\\s*:\\s*\"?([0-9a-fA-F]{32})\"?\\s*,\\s*\"?(?:key|k)\"?\\s*:\\s*\"?([0-9a-fA-F]{32})\"?");
			if (p != null) return p;
			// format 3b: bare hex pair {kid:key} without any labels
			p = regexPair(s, "\\{\\s*\"?([0-9a-fA-F]{32})\"?\\s*:\\s*\"?([0-9a-fA-F]{32})\"?\\s*\\}");
			if (p != null) return p;
			// format 4: base64url dict {"kid":"key"}
			String kidB = regexGroup(s, "\"kid\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"");
			String kB = regexGroup(s, "\"(?:k|key)\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"");
			if ((kidB != null) && (kB != null)) return keyPair(kidB, kB);
		}
		return null;
	}

	@Nullable
	private static String regexGroup(String s, String regex) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(s);
		return m.find() ? m.group(1) : null;
	}

	/** Match a two-group regex and return "g1:g2". */
	@Nullable
	private static String regexPair(String s, String regex) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(s);
		return m.find() ? (m.group(1) + ":" + m.group(2)) : null;
	}

	/** kid/key that are 32-hex or base64url(16 bytes) -> "kid:key" hex. */
	@Nullable
	private static String keyPair(String kid, String key) {
		// a license-server URL or a masked value is NOT an inline key
		if (kid.isEmpty() || key.isEmpty()) return null;
		if (kid.contains("://") || key.contains("://")) return null;
		if (key.contains("***") || kid.contains("***")) return null;

		String kh = isHex32(kid) ? kid.toLowerCase() : b64urlToHex(kid);
		String vh = isHex32(key) ? key.toLowerCase() : b64urlToHex(key);
		if ((kh != null) && (vh != null)) return kh + ":" + vh;
		return null;
	}

	private static boolean isHex32(String v) {
		return v.length() == 32 && v.matches("[0-9a-fA-F]+");
	}

	/**
	 * Playlists mix base64url (- _) and standard base64 (+ /) inside the same
	 * JWK field — accept both by translating the url alphabet first, then
	 * decoding with the lenient standard decoder.
	 */
	@Nullable
	private static String b64urlToHex(String v) {
		String t = v.trim();
		String body = t.replace("-", "+").replace("_", "/").replace("=", "");
		StringBuilder norm = new StringBuilder(body);
		int pad = (4 - (body.length() % 4)) % 4;
		for (int i = 0; i < pad; i++) norm.append('=');
		try {
			byte[] bytes = Base64.getDecoder().decode(norm.toString());
			if (bytes.length != 16) return null;
			StringBuilder sb = new StringBuilder(32);
			for (byte b : bytes) sb.append(String.format("%02x", b));
			return sb.toString();
		} catch (Throwable err) {
			return null;
		}
	}

	/** hex string -> raw bytes. */
	public static byte[] hexToBytes(String hex) {
		byte[] b = new byte[hex.length() / 2];
		for (int i = 0; i < b.length; i++) {
			b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
		}
		return b;
	}

	/** bytes -> base64url WITHOUT padding (AOSP ClearKey rejects '='). */
	public static String toB64Url(byte[] bytes) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}
}
