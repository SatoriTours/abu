"""Check actual PE resources (not arbitrary strings inside the program)."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from win_resources import check_resources

expected=Path(sys.argv[1]).read_bytes()
for f in sys.argv[2:]:
    data=Path(f).read_bytes()
    check_resources(data,expected)
    try:
        check_resources(data.replace(b'PerMonitorV2',b'PerMonitorV1')+expected,expected)
    except ValueError:
        pass
    else:
        raise AssertionError('a manifest outside RT_MANIFEST must not count')
    icon=(Path(__file__).resolve().parents[1]/"art/face0.png").read_bytes()
    assert icon in data
    try:
        check_resources(data.replace(icon,b'x'*len(icon))+icon,expected)
    except ValueError:
        pass
    else:
        raise AssertionError('an icon outside RT_ICON must not count')
    print(Path(f).name, 'RT_GROUP_ICON 101; RT_MANIFEST 1; exact Leaf v6/PerMonitorV2; tamper rejected')
