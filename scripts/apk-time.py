"""Stamp a disposable unsigned APK copy immediately before release signing.

ZIP DOS timestamps have no timezone and two-second precision. Use Beijing
wall time (UTC+8) regardless of the CI runner's timezone. Only overwrite the
four time/date bytes in each header: repacking would lose zipalign padding.
"""
import argparse
import struct
from datetime import datetime, timedelta, timezone
from zipfile import ZipFile


BEIJING = timezone(timedelta(hours=8))


def process(path, expected):
    now = datetime.now(BEIJING) if expected is None else datetime.fromisoformat(expected)
    now = now.replace(microsecond=0, second=now.second & ~1)
    stamp = struct.pack('<HH', (now.hour << 11) | (now.minute << 5) | (now.second // 2),
                        ((now.year - 1980) << 9) | (now.month << 5) | now.day)
    with open(path, 'r+b' if expected is None else 'rb') as stream:
        with ZipFile(stream) as archive:
            central = archive.start_dir
            entries = archive.infolist()
        if not entries:
            raise ValueError('Empty APK')
        for entry in entries:
            stream.seek(central)
            header = stream.read(46)
            stream.seek(entry.header_offset)
            if header[:4] != b'PK\x01\x02' or stream.read(4) != b'PK\x03\x04':
                raise ValueError(f'Invalid ZIP header: {entry.filename}')
            for offset in (entry.header_offset + 10, central + 12):
                stream.seek(offset)
                if expected is None:
                    stream.write(stamp)
                elif stream.read(4) != stamp:
                    raise ValueError(f'Unexpected APK timestamp: {entry.filename}')
            # Variable-length filename, extra fields and comment (byte lengths).
            central += 46 + sum(struct.unpack_from('<HHH', header, 28))
    return now.isoformat()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk')
    parser.add_argument('--verify', metavar='ISO_TIME', help='check only; never modify the signed APK')
    args = parser.parse_args()
    print(process(args.apk, args.verify))
