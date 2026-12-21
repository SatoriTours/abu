"""Build and verify the shared Win32 application resources, including manual builds."""
from pathlib import Path
import struct
import sys


def manifest(leaf):
    return (leaf/"src/leaf/resources/windows/leaf_app.manifest").read_bytes()


def prepare(leaf, output):
    png=(Path(__file__).parent/"art/face0.png").read_bytes()
    (output/"abu.ico").write_bytes(struct.pack("<HHHBBBBHHII",0,1,1,72,72,0,0,1,32,len(png),22)+png)
    (output/"leaf_app.manifest").write_bytes(manifest(leaf))
    (output/"icon.rc").write_text('101 ICON "abu.ico"\n1 24 "leaf_app.manifest"\n', encoding="ascii")


def check_resources(data, expected):
    """Follow the PE32+ data directory, type, numeric ID, language and payload RVA."""
    def uint(pos):
        return struct.unpack_from('<I',data,pos)[0]
    pe=uint(60)
    optional=pe+24
    if data[pe:pe+6]!=b'PE\0\0\x64\x86' or data[optional:optional+2]!=b'\x0b\x02':
        raise ValueError("expected PE32+ x64")
    sections=optional+struct.unpack_from('<H',data,pe+20)[0]
    count=struct.unpack_from('<H',data,pe+6)[0]
    def offset(rva,n):
        for i in range(count):
            pos=sections+40*i
            delta=rva-uint(pos+12)
            if 0<=delta and delta+n<=uint(pos+16):
                return uint(pos+20)+delta
        raise ValueError("missing Windows resources")
    base=offset(uint(optional+128),16)
    def entry(directory,identifier,branch=True):
        names,ids=struct.unpack_from('<HH',data,directory+12)
        for i in range(names,names+ids):
            p=directory+16+8*i
            if identifier is None or uint(p)==identifier:
                link=uint(p+4)
                if bool(link & 0x80000000)!=branch:
                    raise ValueError("bad Windows resource link")
                return base+(link & 0x7fffffff)
        raise ValueError("missing Windows resource "+str(identifier))
    def payload(kind,key):
        leaf=entry(entry(entry(base,kind),key),None,False)
        size=uint(leaf+4)
        start=offset(uint(leaf),size)
        return data[start:start+size]
    group=payload(14,101)
    if len(group)!=20 or struct.unpack_from("<HHH",group)!=(0,1,1):
        raise ValueError("invalid Win32 icon group")
    icon=payload(3,struct.unpack_from("<H",group,18)[0])
    if (payload(24,1)!=expected or b'Microsoft.Windows.Common-Controls' not in expected or
        b'6.0.0.0' not in expected or b'PerMonitorV2' not in expected or
        icon!=(Path(__file__).parent/"art/face0.png").read_bytes()):
        raise ValueError("invalid Win32 manifest or icon")


if __name__=="__main__":
    prepare(Path(sys.argv[1]),Path(sys.argv[2]))
