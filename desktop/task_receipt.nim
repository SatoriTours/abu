## Unconfirmed ordinary tasks survive a process restart without storing bearer tokens.
import std/[json, os, strutils, tempfiles, unicode]
import ./protocol

type TaskReceipt* = object
  id*, content*: string

when defined(windows):
  proc openDigest(handle: var pointer, algorithm: WideCString,
      provider: pointer, flags: uint32): int32
    {.stdcall, importc:"BCryptOpenAlgorithmProvider", dynlib:"bcrypt".}
  proc digest(handle, secret: pointer, secretLen: uint32, data: pointer,
      size: uint32, output: pointer, outputLen: uint32): int32
    {.stdcall, importc:"BCryptHash", dynlib:"bcrypt".}
  proc closeDigest(handle: pointer, flags: uint32): int32
    {.stdcall, importc:"BCryptCloseAlgorithmProvider", dynlib:"bcrypt".}
else:
  from std/openssl import DLLUtilName
  proc digest(data: pointer, size: csize_t, output: pointer): pointer
    {.cdecl, importc:"SHA1", dynlib:DLLUtilName.}

proc receiptFilename(key:string):string =
  # Keep the original SHA-1 filename; reads verify the whole owner tuple.
  var hash: array[20,byte]
  when defined(windows):
    var handle:pointer
    require(openDigest(handle,newWideCString("SHA1"),nil,0)==0)
    defer: discard closeDigest(handle,0)
    require(digest(handle,nil,0,unsafeAddr key[0],key.len.uint32,addr hash[0],hash.len.uint32)==0)
  else:
    require(digest(unsafeAddr key[0],key.len.csize_t,addr hash[0])!=nil)
  for b in hash: result.add toHex(b,2)
  result.add ".json"

proc receiptPath(m:Model):string =
  require(m.bound and validId(m.username) and validId(m.scope.bot) and validId(m.scope.session))
  let root = when defined(abuLoopback): getEnv("ABU_TEST_RECEIPTS")
             else: getConfigDir() / "AbuDesktop" / "task-receipts"
  require(root.isAbsolute and not symlinkExists(root))
  let key = $(%*[m.server,m.username,m.scope.bot,m.scope.session])
  root / receiptFilename(key)

proc readReceipt*(m:Model):TaskReceipt =
  let path = m.receiptPath()
  require(not symlinkExists(path))
  if not fileExists(path): return
  require(getFileSize(path) in 1..65536)
  let j = parseJson(readFile(path))
  require(j.field("server")==m.server and j.field("username")==m.username and
    j.field("botId")==m.scope.bot and j.field("sessionId")==m.scope.session)
  result = TaskReceipt(id:j.field("id"),content:j.field("content"))
  require(validId(result.id) and result.content.runeLen in 1..4000 and not result.content.isSpace)

when defined(windows):
  {.emit:"""
  #include <windows.h>
  static HANDLE lockReceipt(const wchar_t *path) {
      HANDLE h=CreateFileW(path,GENERIC_READ|GENERIC_WRITE,0,NULL,OPEN_ALWAYS,
                           FILE_ATTRIBUTE_NORMAL|FILE_FLAG_OPEN_REPARSE_POINT,NULL);
      return h==INVALID_HANDLE_VALUE?NULL:h;
  }
  static void unlockReceipt(HANDLE h) { CloseHandle(h); }
  """.}
  proc lockReceipt(path:WideCString):pointer {.importc,nodecl.}
  proc unlockReceipt(h:pointer) {.importc,nodecl.}
else:
  {.emit:"""
  #include <fcntl.h>
  #include <sys/file.h>
  #include <unistd.h>
  static int lockReceipt(const char *path) {
      int fd=open(path,O_CREAT|O_RDWR|O_CLOEXEC|O_NOFOLLOW,0600);
      if(fd<0)return -1;
      if(flock(fd,LOCK_EX|LOCK_NB)==0)return fd;
      close(fd);
      return -1;
  }
  static void unlockReceipt(int fd) { close(fd); }
  """.}
  proc lockReceipt(path:cstring):cint {.importc,nodecl.}
  proc unlockReceipt(fd:cint) {.importc,nodecl.}

template lock(path:string) =
  let lockPath = path & ".lock"
  when defined(windows):
    let handle = lockReceipt(newWideCString(lockPath))
    require(handle != nil)
  else:
    let handle = lockReceipt(lockPath.cstring)
    require(handle >= 0)
  defer: unlockReceipt(handle)

proc flushReceipt(file:File):cint {.importc:"fflush",header:"<stdio.h>".}

proc saveReceipt*(m:Model,body:JsonNode,retry:bool) =
  let path = m.receiptPath()
  let folder = path.parentDir
  createDir(folder)
  when not defined(windows):
    setFilePermissions(folder,{fpUserRead,fpUserWrite,fpUserExec})
  lock(path)
  let pending = m.readReceipt()
  let id = body.field("id")
  let content = body.field("content")
  require(validId(id) and content.runeLen in 1..4000 and not content.isSpace and
    body.field("botId")==m.scope.bot and body.field("sessionId")==m.scope.session)
  if retry:
    require(pending == TaskReceipt(id:id,content:content))
    return
  require(pending.id == "")
  let (file, tmp) = createTempFile(".receipt-",".tmp",folder)
  defer: discard tryRemoveFile(tmp)
  try:
    file.write $(%*{"server":m.server,"username":m.username,"botId":m.scope.bot,
      "sessionId":m.scope.session,"id":id,"content":content})
    require(flushReceipt(file)==0)
  finally: file.close()
  createHardlink(tmp,path)

proc discardReceipt*(m:Model,pending:TaskReceipt) =
  let path=m.receiptPath()
  lock(path)
  require(pending.id!="" and m.readReceipt()==pending)
  removeFile(path)

proc confirmReceipt*(m:Model,row:JsonNode) =
  let path = m.receiptPath()
  lock(path)
  let current = m.readReceipt()
  require(current.id != "" and current.id == row.field("id") and current.content == row.field("content") and
    row.field("botId") == m.scope.bot and row.field("sessionId") == m.scope.session)
  removeFile(path)
