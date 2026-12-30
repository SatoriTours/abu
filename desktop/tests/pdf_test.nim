import std/[os, strutils, unittest]
when defined(windows):
  {.passC: "-DABU_PDF_TEST".}
import ../[materials,protocol]

let root=getCurrentDir()
let sample=root / "two pages.pdf"
proc cancelled():bool = true
suite "bounded local PDF":
  test "unsafe path and out of range page":
    for bad in ["relative.pdf","//server/share/x.pdf",root / "bad.pdf",root / "link.pdf"]:
      expect CatchableError: discard readMaterial(bad,1)
    for page in [-1,0,3,10000]:
      expect CatchableError: discard readMaterial(sample,page)
  test "cancelled before rendering":
    expect CatchableError: discard readMaterial(sample,2,cancelled)
  test "in-flight cancellation waits for no rendering result":
    if pdfAvailable():
      var checks=0
      proc stop():bool =
        inc checks
        checks>=2
      expect CatchableError: discard readMaterial(sample,2,stop)
      check checks==2
  test "only the selected landscape page; no text or path":
    if pdfAvailable():
      var pages=0
      let a=readMaterial(sample,2,pageCount=addr pages)
      when defined(windows):
        check pages==2
      else:
        check pages==(if fileExists("/usr/bin/pdfinfo"):2 else:0)
      let (w,h)=dimensions(a.data,a.mime)
      check w>h and w<=1440 and a.name.startsWith("第2页.")
      check "%PDF" notin a.data and "SECRET" notin a.data
      writeFile(root / a.name,a.data)
    else: echo "SKIP renderer unavailable"
