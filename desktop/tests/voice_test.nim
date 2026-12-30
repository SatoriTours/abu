import std/[os, monotimes, times, tempfiles]
import ../[protocol, voice]

when not defined(windows):
  proc exercise() =
    let folder=createTempDir("abu-voice-test-","")
    defer: removeDir(folder)
    defer: stopVoice()
    putEnv("PATH",folder & ":" & getEnv("PATH"))
    template executable(name,script:string) =
      writeFile(folder/name,"#!/bin/sh\nset -eu\n" & script)
      setFilePermissions(folder/name,{fpUserRead,fpUserWrite,fpUserExec})

    executable("arecord","""
  if [ "${ABU_TEST_VOICE_HOLD:-}" = 1 ]; then exec sleep 30; fi
  for item; do out=$item; done
  printf 'synthetic wave' > "$out"
  """)
    executable("whisper-cli","""
  while [ "$#" -gt 0 ]; do
    if [ "$1" = '-of' ]; then shift; out=$1; fi
    shift
  done
  printf 'fixture local dictation' > "$out.txt"
  """)
    executable("espeak-ng","""
  cat > "$ABU_TEST_VOICE_READBACK"
  """)
    let localModel=folder/"fixture.bin"
    writeFile(localModel,"synthetic model marker")
    putEnv("ABU_LOCAL_WHISPER_MODEL",localModel)
    putEnv("ABU_TEST_VOICE_READBACK",folder/"spoken.txt")
    var m=Model(server:"http://127.0.0.1:9999",username:"fixture",scope:Scope(bot:"abu",session:"one"))
    m.bindVerified("local-test-token")
    m.draft="Existing draft"
    m.startVoice()
    let deadline=getMonoTime()+initDuration(seconds=5)
    while voiceActive() and getMonoTime()<deadline:
      discard m.finishVoice()
      sleep(25)
    doAssert not voiceActive() and m.draft=="Existing draft\nfixture local dictation"

    m.startVoice("local readback")
    while voiceActive() and getMonoTime()<deadline:
      discard m.finishVoice()
      sleep(25)
    doAssert not voiceActive() and readFile(folder/"spoken.txt")=="local readback"

    putEnv("ABU_TEST_VOICE_HOLD","1")
    m.startVoice()
    doAssert voiceActive()
    m.scope.session="two"
    doAssert m.finishVoice() and not voiceActive()
    doAssert m.draft=="Existing draft\nfixture local dictation"

    m.startVoice()
    doAssert voiceActive()
    stopVoice()
    doAssert not voiceActive()
    echo "Local voice process: draft only, readback input, ownership invalidation and explicit stop"

  exercise()
