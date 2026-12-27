class Denied(Exception):
    """A recoverable business error. The connection remains usable."""


def require(condition, code="BAD_REQUEST"):
    if not condition:
        raise Denied(code)


def number(value, low=1, high=2_147_483_647):
    require(type(value) is int and low <= value <= high)
    return value


def text(value, limit=80):
    require(isinstance(value, str) and 0 < len(value.strip()) <= limit)
    try:
        value.encode("utf-8")
    except UnicodeError:
        raise Denied("BAD_REQUEST") from None
    return value.strip()
