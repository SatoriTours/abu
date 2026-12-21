import std/[os,monotimes,times,strutils]
import ../[client,protocol]

var m = Model(server:paramStr(1))
let sample = paramStr(2)
let pdf = paramStr(3)
let tooLarge = paramStr(4)
template settle() =
  block:
    let deadline = getMonoTime()+initDuration(seconds=8)
    while m.phase != idle:
      if getMonoTime() > deadline: raise newException(IOError,"timed out in " & $m.phase)
      sleep(15)
      discard m.drain()
proc signIn(m:var Model,name:string) =
  m.username = name
  m.password = "test-only"
  m.login()
template pick(path:string) =
  let serial = m.startDocumentPicker()
  doAssert serial != 0
  m.pickedDocument(serial,path)
  settle()

startClient()
try:
  m.signIn("old")
  settle()
  m.openDocuments()
  settle()
  doAssert "未提供文档接口" in m.note and m.panel == documentsPanel
  m.logout()
  settle()
  m.signIn("family")
  settle()
  doAssert m.ready
  m.newChat()
  settle()
  let original = m.scope.session
  m.draft = "保留普通草稿"
  m.openDocuments()
  settle()
  doAssert m.documents.area == temporaryDocs and m.documents.list.len == 0

  pick(pdf)
  doAssert "501" in m.note and m.documents.view == documentList
  pick(tooLarge)
  doAssert "超出" in m.note and m.documents.view == documentList
  pick(sample)
  doAssert m.documents.write.raw == "PK\x03\x04\0synthetic bytes"
  let key = m.documents.write.key
  m.sendMessage(true)
  doAssert m.phase == idle
  m.confirmDocumentWrite(m.epoch)
  settle()
  doAssert m.documents.view == documentWrite and m.documents.write.key == key
  m.confirmDocumentWrite(m.epoch)
  settle()
  doAssert m.documents.list.len == 1 and m.documents.list[0].name == "资料 & copy.docx"
  let id = m.documents.list[0].id

  m.readListedDocument(id,m.epoch)
  settle()
  doAssert m.documents.page.parts.len == 20 and m.documents.page.next == 20
  m.nextDocumentPage(m.epoch,20)
  settle()
  doAssert m.documents.page.parts.len == 1 and m.documents.page.parts[0].segment == 21 and
    m.documents.page.next == -1
  m.documents.query = "不会命中"
  m.searchDocuments(true)
  settle()
  doAssert m.documents.hits.len == 0 and "没有匹配" in m.note
  m.documents.query = "兰花"
  m.searchDocuments(true)
  settle()
  doAssert m.documents.hits.len == 1
  m.openDocumentHit(m.documents.hits[0],m.epoch)
  settle()
  doAssert m.documents.page.parts.len == 1 and m.documents.page.parts[0].segment == 21

  m.quote = "ordinary-quote"
  m.startDocumentQuestion(m.epoch,"ask")
  doAssert m.documents.view == documentRead and "不能" in m.note
  m.quote = ""
  m.startDocumentQuestion(m.epoch,"ask")
  for q in ["无段落匹配","切换目标"]:
    m.setDocumentQuestion(q,m.epoch)
    m.previewDocument()
    settle()
    doAssert not m.documentAuthorized(m.epoch)
  m.documentListView()
  settle()
  m.readListedDocument(id,m.epoch)
  settle()
  m.startDocumentQuestion(m.epoch,"summarize")
  m.setDocumentQuestion("全文超限",m.epoch)
  m.previewDocument()
  settle()
  doAssert "全文超出" in m.note and not m.documentAuthorized(m.epoch)
  m.documentListView()
  settle()
  m.readListedDocument(id,m.epoch)
  settle()
  m.startDocumentQuestion(m.epoch,"ask")
  m.setDocumentQuestion("缓慢预览",m.epoch)
  m.previewDocument()
  sleep(400) # The loopback fixture holds this response for 850 ms.
  m.choose("star","default")
  settle()
  doAssert m.scope.bot == "star" and m.documents.grant.preview.selection == ""
  m.openDocuments()
  settle()
  doAssert m.documents.list.len == 0
  m.leaveDocuments()
  m.choose("abu",original)
  settle()
  doAssert m.draft == "保留普通草稿"

  m.openDocuments()
  settle()
  m.readListedDocument(id,m.epoch)
  settle()
  m.startDocumentQuestion(m.epoch,"ask")
  m.setDocumentQuestion("兰花是什么颜色？",m.epoch)
  m.previewDocument()
  settle()
  let oldPreview = m.epoch
  doAssert m.documentAuthorized(oldPreview)
  m.refreshDocuments()
  settle()
  m.confirmDocument(oldPreview)
  doAssert m.phase == idle and m.panel == documentsPanel
  m.previewDocument()
  settle()
  doAssert m.documentAuthorized(m.epoch)
  m.confirmDocument(m.epoch)
  settle()
  doAssert m.draft == "保留普通草稿"
  doAssert m.page.rows.len == 1 and m.page.rows[^1].reply == "蓝色。"
  let msg = m.page.rows[^1]
  doAssert msg.documentId == id and msg.documentSources.len == 1
  let cite = msg.documentSources[0]
  doAssert cite.segment == 21 and cite.session == original
  m.editLatest("不能改文档消息")
  m.retryReply() # Direct retry is not an explicit document confirmation.
  doAssert m.phase == idle
  m.refresh()
  settle()
  doAssert m.page.rows[^1].documentSources == msg.documentSources

  m.selected = msg.id
  m.panel = reading
  m.openDocumentSource(msg,cite,m.epoch)
  settle()
  doAssert m.documents.page.parts[0].text == "兰花是蓝色的。"
  m.leaveDocuments()
  doAssert m.panel == reading
  m.panel = home

  m.openDocuments()
  settle()
  m.readListedDocument(id,m.epoch)
  settle()
  m.stageDocumentWrite(docCopy,m.epoch)
  m.confirmDocumentWrite(m.epoch)
  settle()
  doAssert m.documents.area == libraryDocs and m.documents.list.len == 1 and m.documents.list[0].id != id
  m.documentRange(temporaryDocs)
  settle()
  doAssert m.documents.list.len == 1
  m.readListedDocument(id,m.epoch)
  settle()
  m.stageDocumentWrite(docDelete,m.epoch)
  m.confirmDocumentWrite(m.epoch)
  settle()
  doAssert m.documents.list.len == 0
  m.leaveDocuments()
  m.selected = msg.id
  m.panel = reading
  m.openDocumentSource(msg,cite,m.epoch)
  settle()
  doAssert "已删除或不可用" in m.note and m.documents.page.parts.len == 0
  m.leaveDocuments()
  m.logout()
  settle()
  m.signIn("other")
  settle()
  m.openDocuments()
  settle()
  m.documentRange(libraryDocs)
  settle()
  doAssert m.documents.list.len == 0 and m.documents.grant.preview.selection == ""
  echo "document upload receipt, pagination, confirmation, scope and source regression OK"
finally:
  closeClient()
