## Windows only. Never use the interactive account's real profile directory.
import std/[os,tempfiles,strutils,osproc]
import ../[protocol,ownership,vault]
when not defined(windows) or defined(abuLoopback):
  {.error:"requires Windows with production vault code".}
if paramCount()==0:
  let sandbox=createTempDir("abu-dpapi-", "",getAppDir())
  try:
    let child=startProcess(getAppFilename(),args=[sandbox],options={poParentStreams})
    defer:child.close()
    doAssert child.waitForExit(20000)==0
  finally:removeDir(sandbox)
else:
  let sandbox=paramStr(1)
  doAssert sandbox.parentDir==getAppDir() and sandbox.lastPathPart.startsWith("abu-dpapi-")
  doAssert dirExists(sandbox) and not symlinkExists(sandbox)
  for kind,p in walkDir(sandbox):raise newException(IOError,"sandbox not empty")
  putEnv("APPDATA",sandbox)
  doAssert normalizedPath(getConfigDir())==normalizedPath(sandbox)
  doAssert acquireProfile()
  var m=Model(server:"https://offline.invalid", username:"synthetic",remember:true,
    scope:Scope(bot:"abu",session:"default"),draft:"draft-" & newId())
  m.bindVerified(newId())
  doAssert save(m)
  let path=sandbox/"AbuDesktop"/"session.dpapi"
  let ciphertext=readFile(path)
  doAssert m.token notin ciphertext and m.draft notin ciphertext
  let recovered=restore()
  doAssert recovered.bound and recovered.token==m.token and recovered.drafts[0].text==m.draft
  var corrupt=ciphertext
  corrupt[^1]=char(ord(corrupt[^1]) xor 1)
  writeFile(path,corrupt)
  doAssert not restore().bound
  doAssert forget() and not fileExists(path)
  echo "isolated DPAPI write, read, tamper rejection and clear OK"
