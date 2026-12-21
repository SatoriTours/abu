## Window geometry in logical px. The content column never tracks monitor pixels.
import std/unicode

type Geometry* = object
  sidebar*, reading*: int
  narrow*: bool

proc columns*(width:int):Geometry =
  let w=if width>0:width else:1120
  result.narrow=w<880
  result.sidebar=if result.narrow:0 elif w<1200:272 elif w<1400:276 else:284
  let margin=if result.narrow:32 else:result.sidebar+56
  # Keep the reading column editorial and centered on wide windows.
  result.reading=clamp(w-margin,240,760)

proc bubbleWidth*(value:string,reading:int):int =
  let limit=reading*(if reading<540:78 else:68) div 100
  var line=0
  for r in value.runes:
    if r.int==10:line=0
    else:
      line += (if r.int>255:15 elif r.int==9:40
        elif char(r.int) in {'W','w','M','m','@','%'}:14
        elif char(r.int) in {'i','l','.',',',' '}:6 else:10)
    result=max(result,line)
    if result>=limit:break
  result=clamp(result+28,48,limit)


proc minuteLabel*(stamp,previous:string):string =
  # Compare only timestamps in the same source zone; never silently convert
  # the server's time to the machine's local zone.
  proc zone(s:string):int =
    if s.len<19 or s[4]!='-' or s[7]!='-' or s[10] notin {'T',' '} or
       s[13]!=':' or s[16]!=':':return -1
    for i in 0..<19:
      if i notin [4,7,10,13,16] and s[i] notin {'0'..'9'}:return -1
    result=19
    if result<s.len and s[result]=='.':
      inc result
      while result<s.len and s[result] in {'0'..'9'}:inc result
  let a=zone(stamp)
  if a<0:return stamp
  let b=zone(previous)
  if b>=0 and stamp[a..^1]==previous[b..^1] and stamp[0..9]==previous[0..9]:
    if stamp[11..15]!=previous[11..15]:return stamp[11..15]
    return ""
  stamp[0..9] & " " & stamp[11..15]
