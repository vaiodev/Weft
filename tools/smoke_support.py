import hashlib
from urllib.request import Request, urlopen


SMOKE_USER = "WeftSmoke"


def quote(arg):
    return '"' + str(arg).replace('\\', '\\\\').replace('"', '\\"') + '"'


def artifact(directory, pin, offline):
    path = directory / pin["filename"]
    if path.exists():
        data = path.read_bytes()
    elif offline:
        raise FileNotFoundError(path)
    else:
        request = Request(pin["url"], headers={"User-Agent": "Weft Fabric smoke test"})
        with urlopen(request, timeout=60) as response:
            data = response.read()
    actual = hashlib.sha256(data).hexdigest()
    if actual != pin["sha256"]:
        raise ValueError(f"{path}: expected SHA-256 {pin['sha256']}, got {actual}")
    if not path.exists():
        with path.open("xb") as out:
            out.write(data)
    return path
