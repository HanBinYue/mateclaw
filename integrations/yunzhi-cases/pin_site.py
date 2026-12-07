"""Remember the certificate initially presented by the configured demonstration site."""
import os
import ssl
from pathlib import Path


def default_site_certificate():
    path = Path(os.environ["LOCALAPPDATA"]) / "MateClaw" / "yunzhi-cases" / "site.pem"
    if not path.exists():
        # Only the TLS handshake is performed during first use. No credentials are sent.
        pem = ssl.get_server_certificate(("172.16.201.80", 443), timeout=6)
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            with path.open("x", encoding="ascii") as out:
                out.write(pem)
        except FileExistsError:
            pass
    return str(path)


if __name__ == "__main__":
    print(default_site_certificate())
