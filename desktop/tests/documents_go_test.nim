## Runs only against the loopback Go household with its synthetic provider.
import std/[json, os, strutils, tempfiles, times, monotimes]
import ../[client, protocol]

proc textPdf():string =
  result="%PDF-1.4\n"
  var offsets:seq[int]
  template obj(body:string) =
    offsets.add result.len
    result.add $offsets.len & " 0 obj\n" & body & "\nendobj\n"
  obj("<< /Type /Catalog /Pages 2 0 R >>")
  obj("<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>")
  for i in 5..6:
    obj("<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 7 0 R >> >> " &
      "/MediaBox [0 0 200 200] /Contents " & $i & " 0 R >>")
  for value in ["Violet cobalt on page one","Saffron pine on page two"]:
    let stream="BT /F1 12 Tf 20 140 Td (" & value & ") Tj ET\n"
    obj("<< /Length " & $stream.len & " >>\nstream\n" & stream & "endstream")
  obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
  let start=result.len
  result.add "xref\n0 8\n0000000000 65535 f \n"
  for offset in offsets:
    result.add align($offset,10,'0') & " 00000 n \n"
  result.add "trailer\n<< /Size 8 /Root 1 0 R >>\nstartxref\n" & $start & "\n%%EOF\n"

var m=Model(server:paramStr(1),username:"family",password:"test-only")
proc settle() =
  let deadline=getMonoTime()+initDuration(seconds=12)
  while m.phase!=idle:
    doAssert getMonoTime()<deadline,$m.phase
    sleep(10)
    discard m.drain()
proc upload(path:string) =
  let serial=m.startDocumentPicker()
  doAssert serial!=0
  m.pickedDocument(serial,path)
  settle()
  doAssert m.documents.write.kind==docUpload,m.note
  m.confirmDocumentWrite(m.epoch)
  settle()
  doAssert m.documents.list.len==1,m.note

let folder=createTempDir("abu-doc-wire-","")
startClient()
try:
  let pdf=folder / "sample.pdf"
  let txt=folder / "notes.txt"
  writeFile(pdf,textPdf())
  writeFile(txt,"Saffron summary from the personal document.\n\nViolet is also described.")
  m.login()
  settle()
  m.newChat()
  settle()
  m.openDocuments()
  settle()
  upload(pdf)
  let paper=m.documents.list[0]
  m.readListedDocument(paper.id,m.epoch)
  settle()
  doAssert m.documents.page.parts.len==2 and m.documents.page.parts[^1].page==2,m.note
  m.startDocumentQuestion(m.epoch,"ask",2)
  m.setDocumentQuestion("关于第 2 页 Saffron pine",m.epoch)
  m.previewDocument()
  settle()
  doAssert m.documentAuthorized(m.epoch),m.note
  m.confirmDocument(m.epoch)
  settle()
  doAssert m.page.rows[^1].documentSources[0].page==2,m.note
  m.openDocuments()
  settle()
  m.toggleDocumentPick(paper,m.epoch)
  m.documentRange(libraryDocs)
  settle()
  upload(txt)
  let notes=m.documents.list[0]
  m.toggleDocumentPick(notes,m.epoch)
  m.orderDocumentPick(1,-1,m.epoch)
  m.startSelectedQuestion(m.epoch,"compare")
  m.previewDocument()
  settle()
  let preview=m.documents.grant.preview
  doAssert preview.groups.len==2 and preview.groups[0].info==notes and preview.groups[1].info==paper,m.note
  for i in 0..<preview.reviewCount:
    m.confirmDocumentPage(m.epoch,i)
  doAssert m.documentAuthorized(m.epoch)
  m.confirmDocument(m.epoch)
  settle()
  let row=m.page.rows[^1]
  doAssert row.reply=="本地合成结果" and row.documentIds == @[notes.id,paper.id],m.note
  doAssert row.documentSources[^1].page==2 and row.documentSources[^1].id==paper.id
  m.selected=row.id
  m.panel=reading
  m.openDocumentSource(row,row.documentSources[^1],m.epoch)
  settle()
  doAssert "Saffron" in m.documents.page.parts[0].text
  m.leaveDocuments()
  m.panel=exportPanel
  let artifact=folder / "history.jsonl"
  m.exportPath=artifact
  m.startExport()
  settle()
  doAssert fileExists(artifact),m.note
  let lines=readFile(artifact).strip.splitLines
  let sources=parseJson(lines[1])["documentSources"]
  doAssert sources[sources.len-1]{"page"}.getInt==2 and "Saffron" in sources[sources.len-1].field("text")
  doAssert "selectionId" notin readFile(artifact)
  echo "Go document wire: two-page PDF, scoped page preview, ordered mixed compare, source read and export OK"
finally:
  closeClient()
  removeDir(folder)
