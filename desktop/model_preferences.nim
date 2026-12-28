import std/[json, os, tempfiles]
import ./[protocol, model_config]
when not defined(abuLoopback):
  import ./ownership

const prefsLimit = 256 * 1024

proc readPreferences(path: string): JsonNode =
  if not fileExists(path): return newJObject()
  require(getFileSize(path) <= prefsLimit)
  result = parseJson(readFile(path))
  require(result.kind == JObject)

proc preferenceKey(m: Model): string = m.server & "|" & m.username

proc loadModelPreference*(m: Model, path: string): ModelPreference =
  if not m.bound: return
  try:
    let saved = readPreferences(path){m.preferenceKey()}
    if saved != nil:
      let choice = ModelPreference(source:saved.field("source"),id:saved.field("id"))
      if choice.valid: result = choice
  except CatchableError: discard

proc saveModelPreference*(m: Model, path: string): bool =
  if not m.bound or not m.newModel.valid: return false
  try:
    let data = readPreferences(path)
    data[m.preferenceKey()] = %*{"source":m.newModel.source,"id":m.newModel.id}
    let raw = $data
    require(raw.len <= prefsLimit)
    let dir = path.parentDir
    createDir(dir)
    let (file,tmp) = createTempFile(".model-preferences-", ".tmp", dir)
    defer: discard tryRemoveFile(tmp)
    try: file.write(raw)
    finally: file.close()
    moveFile(tmp,path)
    result = true
  except CatchableError: discard

proc loadModelPreference*(m: Model): ModelPreference =
  when not defined(abuLoopback):
    if ownsProfile and getConfigDir().isAbsolute:
      result = m.loadModelPreference(getConfigDir() / "AbuDesktop" / "model-preferences.json")

proc saveModelPreference*(m: Model): bool =
  when defined(abuLoopback):
    result = true
  else:
    if ownsProfile and getConfigDir().isAbsolute:
      result = m.saveModelPreference(getConfigDir() / "AbuDesktop" / "model-preferences.json")
