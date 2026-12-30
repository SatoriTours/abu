import std/[os,strutils]
import ./protocol

{.compile:"document_file.c".}
proc abuReadDocument(path:cstring,data:pointer,limit:cint):cint {.importc,cdecl.}

proc readDocumentFile*(path:string, group=false):tuple[name,raw,code:string] =
  if not path.isAbsolute or path.len >= 32768 or '\0' in path:
    return ("","","local_document_unreadable")
  let name = extractFilename(path)
  if not documentName(name): return ("","","invalid_document_name")
  let dot = name.rfind('.')
  case (if dot < 0: "" else: name[dot..^1].toLowerAscii)
  of ".txt",".md",".markdown",".csv",".docx",".pdf": discard
  of ".png",".jpg",".jpeg":
    if not group:return ("","","unsupported_document_format")
  else: return ("","","unsupported_document_format")
  var raw = newString(maxDocumentFile)
  let n = abuReadDocument(path.cstring,addr raw[0],maxDocumentFile.cint)
  if n == -2: return ("","","document_limit")
  if n == 0: return ("","","empty_document")
  if n < 0: return ("","","local_document_unreadable")
  raw.setLen(int(n))
  (name,raw,"")
