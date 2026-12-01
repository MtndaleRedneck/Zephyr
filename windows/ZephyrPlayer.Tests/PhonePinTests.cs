using System;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Xunit;

namespace ZephyrPlayer.Tests;

/// <summary>The Player's phone stream is HTTPS and trusts exactly one thing: the pinned public-key hash the phone sent.
/// A throwaway TLS server on loopback stands in for the phone's stream server.</summary>
public sealed class PhonePinTests
{
    private sealed class TlsPhone : IDisposable
    {
        private readonly TcpListener _l = new(IPAddress.Loopback, 0);
        private readonly X509Certificate2 _cert;
        private readonly byte[] _body;
        internal int Port => ((IPEndPoint)_l.LocalEndpoint).Port;
        internal string PinHex { get; }
        internal TlsPhone(byte[] body)
        {
            _body = body;
            using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var req = new CertificateRequest("CN=bingemote-phone", key, HashAlgorithmName.SHA256);
            using var tmp = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(30));
            _cert = new X509Certificate2(tmp.Export(X509ContentType.Pfx));
            PinHex = Convert.ToHexString(SHA256.HashData(_cert.PublicKey.ExportSubjectPublicKeyInfo())).ToLowerInvariant();
            _l.Start();
            _ = Task.Run(async () =>
            {
                while (true)
                {
                    TcpClient c;
                    try { c = await _l.AcceptTcpClientAsync(); } catch { break; }
                    _ = Task.Run(() => Serve(c));
                }
            });
        }
        private void Serve(TcpClient c)
        {
            try
            {
                using var _ = c;
                using var ssl = new SslStream(c.GetStream(), false);
                ssl.AuthenticateAsServer(_cert, false, System.Security.Authentication.SslProtocols.Tls12 | System.Security.Authentication.SslProtocols.Tls13, false);
                var sb = new StringBuilder(); int b;
                while (!sb.ToString().EndsWith("\r\n\r\n") && (b = ssl.ReadByte()) >= 0) sb.Append((char)b);
                var head = $"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-{_body.Length - 1}/{_body.Length}\r\nContent-Length: {_body.Length}\r\nConnection: close\r\n\r\n";
                ssl.Write(Encoding.ASCII.GetBytes(head)); ssl.Write(_body); ssl.Flush();
            }
            catch { }
        }
        public void Dispose() => _l.Stop();
    }

    [Fact]
    public void RightPin_StreamsBytes()
    {
        var data = new byte[5000]; new Random(3).NextBytes(data);
        using var phone = new TlsPhone(data);
        var uri = new Uri($"https://127.0.0.1:{phone.Port}/s/tok/1");
        PhonePins.Set(uri, PhonePins.Parse(phone.PinHex)!);
        using var s = new PeerRangeStream(uri);
        var got = new byte[data.Length]; var n = 0;
        while (n < got.Length) { var r = s.Read(got, n, got.Length - n); if (r <= 0) break; n += r; }
        Assert.Equal(data.Length, n);
        Assert.Equal(data, got);
    }

    [Fact]
    public void WrongPin_NoBytes()
    {
        using var phone = new TlsPhone(new byte[100]);
        var uri = new Uri($"https://127.0.0.1:{phone.Port}/s/tok/1");
        PhonePins.Set(uri, new byte[32]);
        Assert.ThrowsAny<Exception>(() => new PeerRangeStream(uri));
    }

    [Fact]
    public void UnpinnedHttpsSourceIsRefusedBeforeAnyConnection()
    {
        var uri = new Uri("https://127.0.0.1:1/s/never-pinned/1");
        Assert.False(PhonePins.Has(uri));
        Assert.False(PhonePins.Matches(uri, null));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("ABCDEF")]
    [InlineData("zz00000000000000000000000000000000000000000000000000000000000000")]
    [InlineData("AB00000000000000000000000000000000000000000000000000000000000000")]
    public void BadPinsAreRefused(string? hex) => Assert.Null(PhonePins.Parse(hex));

    [Fact]
    public void GoodPinParses() => Assert.Equal(32, PhonePins.Parse(new string('a', 64))!.Length);
}
