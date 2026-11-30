"""ASCII identifiers and decimal tokens from OpenSCAD 2021.01 src/lexer.l."""
import re

# Flex chooses the longest match. A number wins a tie with an identifier, so
# 1e2 is a number, 1e2x is one identifier and 1e+2 has a signed exponent.
_SUFFIX = r"[A-Za-z0-9_]"
_EXPONENT = r"(?:[eE][+-]?[0-9]+)?"
NUMBER = (rf"(?:[0-9]+\.[0-9]*{_EXPONENT}|\.[0-9]+{_EXPONENT}|"
          rf"[0-9]+[eE][+-][0-9]+|[0-9]+(?:[eE][0-9]+)?(?!{_SUFFIX}))")
IDENTIFIER = rf"(?:[$]{_SUFFIX}+|(?!{NUMBER}){_SUFFIX}+)"


def is_identifier(name):
    return isinstance(name, str) and re.fullmatch(IDENTIFIER, name) is not None
