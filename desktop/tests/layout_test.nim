import std/[unittest,strutils]
import ../layout

suite "desktop visual geometry (logical pixels)":
  test "navigation collapses on logical width, while reading stays bounded":
    let full=columns(1280)
    check (full.sidebar,full.reading)==(276,760)
    check columns(1120).sidebar==272
    check columns(1120).reading==760
    check not columns(880).narrow
    for w in [879,720,540,420]:
      let c=columns(w)
      check c.narrow and c.reading<=w-32 and c.reading>0
    check columns(1920).reading==760
    check columns(1440).sidebar==284
    check columns(420).sidebar==0
  test "short, multiline and very long prompts hug content without escaping":
    check bubbleWidth("好的",720)<96
    check bubbleWidth("markdown",720)>=108
    check bubbleWidth("WWW",720)>=70
    check bubbleWidth("好\n好的",720)==bubbleWidth("好的",720)
    check bubbleWidth("周末去哪里散步？",720)>bubbleWidth("好的",720)
    check bubbleWidth("长".repeat(4000),720)<=490
    check bubbleWidth("wide".repeat(999),360)<=281


  test "group only consecutive minutes with the same source zone":
    let t="2026-12-12T09:40:02+08:00"
    check minuteLabel(t,"")=="2026-12-12 09:40"
    check minuteLabel("2026-12-12T09:40:59.996+08:00",t)==""
    check minuteLabel("2026-12-12T09:41:00+08:00",t)=="09:41"
    check minuteLabel("2026-12-13T09:40:00+08:00",t)=="2026-12-13 09:40"
    check minuteLabel("2026-12-12T09:40:02Z",t)!=""
    check minuteLabel("待核对","待核对")=="待核对"
    check minuteLabel("2026-12-12T09:xx:00Z","")=="2026-12-12T09:xx:00Z"
