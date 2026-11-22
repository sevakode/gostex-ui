"""Publish a verified sibling path without replacing an existing name."""
import ctypes
import errno
import os
import sys

source, target = map(os.fsencode, sys.argv[1:])
if os.path.dirname(source) != os.path.dirname(target):
    sys.exit(2)
libc = ctypes.CDLL(None, use_errno=True)
if sys.platform.startswith("linux"):
    rename = getattr(libc, "renameat2", None)
    if rename is None:
        sys.exit(2)
    rename.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
    result = rename(-100, source, -100, target, 1)  # AT_FDCWD, RENAME_NOREPLACE
elif sys.platform == "darwin":
    rename = libc.renamex_np
    rename.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint]
    result = rename(source, target, 4)  # RENAME_EXCL
else:
    sys.exit(2)

if result:
    sys.exit(10 if ctypes.get_errno() in (errno.EEXIST, errno.ENOTEMPTY) else 2)
