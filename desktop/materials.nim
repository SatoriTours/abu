import std/[os, strutils, unicode]
import ./protocol
type Cancelled* = proc():bool {.closure,gcsafe.}
{.compile:"pdf.c".}
when defined(windows):
  {.passL:"-lruntimeobject -lole32".}
  proc abuPdfChild(id:cstring):cint {.importc.}
  # A conversion has no application window, profile, network or user session.
  if paramCount()==2 and paramStr(1)=="--render-page":
    quit(int(abuPdfChild(paramStr(2).cstring)))

proc abuPdfStart(path:cstring,page:cint):pointer {.importc.}
proc abuPdfPoll(handle:pointer,data:pointer):cint {.importc.}
proc abuPdfClose(handle:pointer) {.importc.}

proc pdfAvailable*():bool =
  when defined(windows): true
  else: fileExists("/usr/bin/pdftoppm")

proc render(path:string,page:int,cancel:Cancelled):string =
  require(pdfAvailable() and page in 1..9999 and (cancel==nil or not cancel()))
  let job=abuPdfStart(path.cstring,cint(page))
  require(job!=nil)
  defer: abuPdfClose(job)
  result=newString(maxBytes)
  while cancel==nil or not cancel():
    let n=abuPdfPoll(job,addr result[0])
    require(n>=0 and n<=maxBytes)
    if n>0:
      result.setLen(n)
      return
  raise newException(IOError,"cancelled")

proc preview*(name,data:string):Material =
  require(name.runeLen in 1..120 and name.find({'/','\\',':','\0'..'\x1f'}) < 0 and
    validateUtf8(name) == -1 and data.len in 1..maxBytes)
  let mime = case splitFile(name).ext.toLowerAscii
    of ".png": "image/png"
    of ".jpg",".jpeg": "image/jpeg"
    of ".txt",".md",".csv",".json",".log": "text/plain"
    else: ""
  if mime == "text/plain":
    require(validText(data))
  else: discard dimensions(data,mime)
  Material(name:name,mime:mime,data:data)

proc readMaterial*(path:string,page=1,cancel:Cancelled=nil):Material =
  require(path.isAbsolute and path.len<32768 and '\0' notin path)
  when defined(windows):
    require(path.len>=4 and path[0] in Letters and path[1..2]==":\\" and
      path.find(':',2)<0 and '/' notin path)
  if path.splitFile.ext.toLowerAscii == ".pdf":
    const suffix=when defined(windows):".png" else:".jpg"
    return preview("第" & $page & "页" & suffix,render(path,page,cancel))
  require(not symlinkExists(path) and fileExists(path))
  let size = getFileSize(path)
  require(size in 1..maxBytes)
  let f = open(path,fmRead)
  defer: f.close()
  var data = newString(size.int)
  require(f.readBuffer(addr data[0],data.len) == data.len and f.endOfFile)
  preview(extractFilename(path),data)
