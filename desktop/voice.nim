# Local OS speech processes are owned by one window. Speech never uses the chat transport.
import std/[os, osproc, streams, strutils, unicode, monotimes, times]
when not defined(windows): import std/tempfiles
import ./protocol

type
  VoiceStage = enum voiceSpeech,voiceCapture,voiceDecode
  VoiceWork = object
    process: Process
    stage: VoiceStage
    binding: Binding
    scope: Scope
    directory, engine, modelPath: string
    deadline: MonoTime
    reading: bool

var voice: VoiceWork

proc voiceActive*(): bool = voice.process != nil

proc stopVoice*() =
  if voice.process != nil:
    try:
      if voice.process.running:
        voice.process.terminate()
        if voice.process.waitForExit(300) == -1:
          voice.process.kill()
          discard voice.process.waitForExit(500)
    finally: voice.process.close()
  if voice.directory != "":
    try:removeDir(voice.directory)
    except OSError: discard
  voice = VoiceWork()

proc voiceMatches(m:Model):bool =
  m.bound and voice.binding==m.binding and voice.scope.bot==m.scope.bot and voice.scope.session==m.scope.session

proc voiceDue*(m:Model):bool =
  voiceActive() and (not m.voiceMatches() or getMonoTime()>=voice.deadline or not voice.process.running)

proc openVoice(command:string,args:seq[string],input="") =
  if command=="":raise newException(IOError,"missing local speech tool")
  voice.process=startProcess(command,args=args,options={poStdErrToStdOut})
  if input!="":voice.process.inputStream.write(input)
  voice.process.inputStream.close()

proc startVoice*(m:var Model,read="") =
  if voiceActive():
    stopVoice()
    m.note="已停止本地语音"
    return
  if not m.bound or m.phase!=idle or m.older:return
  voice.binding=m.binding
  voice.scope=m.scope
  voice.reading=read!=""
  voice.deadline=getMonoTime()+initDuration(seconds=if voice.reading:180 else:30)
  try:
    when defined(windows):
      let setup="[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; Add-Type -AssemblyName System.Speech;"
      let script=if voice.reading:
        setup & "[Console]::InputEncoding=[System.Text.Encoding]::UTF8; " &
          "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer; $s.SetOutputToDefaultAudioDevice(); $s.Speak([Console]::In.ReadToEnd());"
        else:setup & "$s=New-Object System.Speech.Recognition.SpeechRecognitionEngine; " &
          "$s.SetInputToDefaultAudioDevice(); $s.LoadGrammar((New-Object System.Speech.Recognition.DictationGrammar)); " &
          "$r=$s.Recognize([TimeSpan]::FromSeconds(12)); if($null -eq $r){exit 2}; [Console]::Write($r.Text);"
      openVoice(findExe("powershell.exe"),@["-NoProfile","-NonInteractive","-Command",script],read)
    else:
      if voice.reading:
        let ng=findExe("espeak-ng")
        let speaker=if ng!="":ng else:findExe("espeak")
        let language=getEnv("LANG").split({'_','.'})[0]
        let accent=if language in ["zh","en","fr","de","es","ja"]: language else:"en"
        openVoice(speaker,@["-v",accent,"--stdin"],read)
      else:
        voice.engine=findExe("whisper-cli")
        voice.modelPath=getEnv("ABU_LOCAL_WHISPER_MODEL")
        let recorder=findExe("arecord")
        if voice.engine=="" or recorder=="" or not voice.modelPath.isAbsolute or not fileExists(voice.modelPath):
          raise newException(IOError,"missing local speech model")
        voice.directory=createTempDir("abu-voice-","")
        voice.stage=voiceCapture
        openVoice(recorder,@["-q","-f","S16_LE","-r","16000","-c","1","-d","10",voice.directory/"capture.wav"])
    m.note=if voice.reading:"正在本地朗读，可从更多菜单停止" else:"正在用本地麦克风识别，结果只放入可编辑草稿"
  except CatchableError:
    stopVoice()
    when defined(windows):
      m.note="系统本地语音不可用。请检查麦克风权限和 Windows 已安装的语音与识别语言。"
    else:
      m.note=if read!="":"缺少可用的 eSpeak 本地朗读。请安装 espeak-ng 或使用文字。"
        else:"本地识别需要 arecord、whisper-cli 及 ABU_LOCAL_WHISPER_MODEL 指向已安装的本地模型。可继续输入文字。"

proc finishVoice*(m:var Model):bool =
  if not voiceDue(m):return false
  if not m.voiceMatches() or getMonoTime()>=voice.deadline:
    if m.voiceMatches():m.note="本地语音处理超时，请重试"
    stopVoice()
    return true
  var outcome=voice.process.peekExitCode()
  var text=""
  try:
    if not voice.reading and voice.stage==voiceSpeech and outcome==0:text=voice.process.outputStream.readAll().strip()
    voice.process.close()
    voice.process=nil
    if voice.stage==voiceCapture and outcome==0:
      voice.stage=voiceDecode
      openVoice(voice.engine,@["-m",voice.modelPath,"-f",voice.directory/"capture.wav","-nt","-np","-l","auto",
        "-otxt","-of",voice.directory/"result"])
      return false
    if voice.stage==voiceDecode and outcome==0:
      let output=voice.directory/"result.txt"
      if fileExists(output) and getFileSize(output)<=16*1024:text=readFile(output).strip()
    if outcome!=0:m.note="本地语音未完成，请检查麦克风权限、音频设备及离线语言。"
    elif voice.reading:m.note="本地朗读已结束"
    elif text.isEmptyOrWhitespace or validateUtf8(text) != -1:m.note="没有识别到可用文字"
    else:
      let next=if m.draft=="":text else:m.draft & "\n" & text
      if next.runeLen>4000:m.note="识别文字加草稿超过 4000 字，请先缩短草稿"
      else:
        m.draft=next
        inc m.reset
        m.note="已填入可编辑草稿"
  except CatchableError:
    m.note="无法读取本地语音结果"
  stopVoice()
  return true
