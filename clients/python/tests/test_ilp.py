import pytest

from chronovault import format_line


def test_format_escapes_and_types():
    line = format_line("my table", {"sym": "BTC USD", "v,x": "a=b"}, {"px": 1.5, "n": 3, "ok": True, "s": 'q"x\\', "none": None}, 1000)
    assert line == 'my\\ table,sym=BTC\\ USD,v\\,x=a\\=b px=1.5,n=3i,ok=t,s="q\\"x\\\\" 1000'
    assert format_line("t", None, {"b": False}) == "t b=f"
    assert format_line("t", {"x": None}, {"v": 1}) == "t v=1i"


def test_format_rejects_bad_values():
    with pytest.raises(ValueError):
        format_line("t", {}, {"v": float("nan")})
    with pytest.raises(ValueError):
        format_line("t", {}, {"v": None})
