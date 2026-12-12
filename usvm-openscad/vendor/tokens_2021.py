"""Lexical rules shared by the source scanner, PEG and witness serializer."""
import os
import re
import unicodedata


# Flex chooses the longest match. A number wins a tie with an identifier, so
# 1e2 is a number, 1e2x is one identifier and 1e+2 has a signed exponent.
_SUFFIX = r"[A-Za-z0-9_]"
_EXPONENT = r"(?:[eE][+-]?[0-9]+)?"
NUMBER = (rf"(?:[0-9]+\.[0-9]*{_EXPONENT}|\.[0-9]+{_EXPONENT}|"
          rf"[0-9]+[eE][+-][0-9]+|[0-9]+(?:[eE][0-9]+)?(?!{_SUFFIX}))")
IDENTIFIER = rf"(?:[$]{_SUFFIX}+|(?!{NUMBER}){_SUFFIX}+)"
_MODERN_NUMBER = rf"(?:0x[0-9a-fA-F]+(?!{_SUFFIX})|{NUMBER})"
# As in lexer.l, first collect the raw token, then validate its NFC spelling.
# A digit-leading identifier can contain ASCII only. 0x12z is still a name.
_NON_ASCII = r"[^\x00-\x7f\u00a0\ufeff]"
_MODERN_IDENTIFIER = (rf"(?:(?:[a-zA-Z_$]|{_NON_ASCII})(?:{_SUFFIX}|{_NON_ASCII})*"
                      rf"|(?!{_MODERN_NUMBER})[0-9]{_SUFFIX}*)")


def modern():
    return os.environ.get("USVM_OPENSCAD_STANDARD") in ("2026.11-RC1", "2026-dev")


def number_pattern():
    return _MODERN_NUMBER if modern() else NUMBER


def identifier_pattern():
    return _MODERN_IDENTIFIER if modern() else IDENTIFIER


def keyword_pattern(word):
    # A combining mark is part of the identifier even next to an ASCII keyword.
    return rf"{word}(?!{_SUFFIX}|{_NON_ASCII})"


def whitespace():
    return "\t\n\r \u00a0" + ("\ufeff" if modern() else "")


def identifier_name(name):
    if not modern() or name.isascii():
        return name
    from .unicode_16 import ID_START, ID_CONTINUE
    normalized = unicodedata.normalize("NFC", name)
    if not re.fullmatch(f"[A-Za-z_\u0024{ID_START}][A-Za-z0-9_{ID_CONTINUE}]*", normalized):
        raise ValueError(f"Invalid OpenSCAD identifier: {name!r}")
    return normalized


def is_identifier(name):
    if not isinstance(name, str) or not re.fullmatch(identifier_pattern(), name):
        return False
    try:
        identifier_name(name)
    except ValueError:
        return False
    return True


def number_value(text):
    if text.startswith("0x"):
        # OpenSCAD converts through strtoull, including saturation on overflow.
        digits = text[2:].lstrip("0") or "0"
        return float(int(digits, 16) if len(digits) <= 16 else (1 << 64) - 1)
    return float(text)
