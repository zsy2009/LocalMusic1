# MusicCloud IPv4 HTTP / IPv6 HTTPS deployment

## Current backend layout

MusicCloud serves the same FastAPI application on port `8000` with different
protocols per IP family:

```text
IPv4 client or proxy  ->  http://<IPv4>:8000
IPv6 client or proxy  ->  https://[<IPv6>]:8000
```

The project does not start Caddy and does not use an internal intermediate
listener.

## Startup

- Service launcher: `D:\MusicCloud\backend\run_service.bat`
- Manual launcher: `D:\MusicCloud\start_backend_public.bat`
- IPv4 listener: `0.0.0.0:8000` over HTTP
- IPv6 listener: `[::]:8000` over HTTPS

`backend/run_public.py` starts two child servers so HTTP and HTTPS do not share
one socket. The IPv6 child disables the weekly background scan to avoid running
the same scheduled scan twice.

## TLS certificate

The IPv6 HTTPS listener automatically creates a local self-signed certificate
when no certificate is present:

- Certificate: `D:\MusicCloud\backend\data\tls\musiccloud-local-ipv6.crt`
- Private key: `D:\MusicCloud\backend\data\tls\musiccloud-local-ipv6.key`

`backend/data/tls/` is ignored by Git. Do not upload the private key.

Browsers and reverse proxies may warn about the self-signed certificate unless
they explicitly trust it or skip upstream verification. If Lucky forwards to the
IPv6 backend, set its upstream target to HTTPS, for example:

`https://[::1]:8000`

If Lucky forwards to the IPv4 backend, keep HTTP:

`http://127.0.0.1:8000`

## URL cleanliness

The frontend no longer appends `uiBuild`, `v`, or other cache-busting query
parameters to the page URL or static resource URLs.

## Checks

```powershell
Get-NetTCPConnection -State Listen -LocalPort 8000
curl.exe --noproxy * http://127.0.0.1:8000/
curl.exe --noproxy * -k -g https://[::1]:8000/
```

Expected result:

- `127.0.0.1:8000` returns HTTP `200`.
- `[::1]:8000` returns HTTPS `200` with `-k` unless the certificate is trusted.
