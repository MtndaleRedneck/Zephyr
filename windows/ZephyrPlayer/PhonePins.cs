using System;
using System.Text.RegularExpressions;

namespace ZephyrPlayer;

/// <summary>The pinned public-key hash of the phone's stream server, per host:port, set only after the play request
/// passed the source policy (same-peer private address, https, expected path shape) and carried a 64-hex pin.</summary>
internal static class PhonePins
{
    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string,byte[]> Pins = new();
    private static string Key(Uri u) => u.Host + ":" + u.Port;
    internal static byte[]? Parse(string? hex)
    {
        if (hex == null || !Regex.IsMatch(hex, "^[0-9a-f]{64}$")) return null;
        return Convert.FromHexString(hex);
    }
    internal static void Set(Uri u, byte[] pin) { if (Pins.Count > 64) Pins.Clear(); Pins[Key(u)] = pin; }
    internal static bool Has(Uri u) => Pins.ContainsKey(Key(u));
    internal static void ClearForTests() => Pins.Clear();
    /// <summary>Tests only (internal, never set by product code): lets the byte-serving tests run against a plain local HTTP fixture.
    /// With it off, which is always the case in the product, an http:// source is refused here and by PlaybackSourcePolicy.</summary>
    internal static bool TestPlainHttp;
    internal static bool Matches(Uri? u, System.Security.Cryptography.X509Certificates.X509Certificate2? cert)
    {
        if (u == null || cert == null || !Pins.TryGetValue(Key(u), out var want)) return false;
        var got = System.Security.Cryptography.SHA256.HashData(cert.PublicKey.ExportSubjectPublicKeyInfo());
        return System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(got, want);
    }
}
