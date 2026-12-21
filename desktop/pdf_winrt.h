/* Windows.Data.Pdf, Windows.Storage.Streams and Windows.Foundation ABI.
   The MinGW toolchain has no generated Pdf projections. Keep the two
   GetResults signatures distinct; Status/Cancel belong to IAsyncInfo,
   not the default async-operation interface. Only the child uses WinRT. */
typedef struct PdfStatics PdfStatics;
typedef struct PdfDoc PdfDoc;
typedef struct PdfPage PdfPage;
typedef struct Options Options;
typedef struct Load Load;
typedef struct Action Action;
typedef struct Info Info;
typedef IUnknown RandomStream;
typedef struct {float width,height;} PageSize;
#define METHOD(name,...) HRESULT (STDMETHODCALLTYPE *name)(__VA_ARGS__)
#define INSPECTABLE IUnknownVtbl base; void *getIids,*getClassName,*getTrustLevel
typedef struct {
    INSPECTABLE;
    void *loadFile,*loadFileWithPassword;
    METHOD(load, PdfStatics*,RandomStream*,Load**);
} StaticsVtbl;
struct PdfStatics {const StaticsVtbl *v;};
typedef struct {
    INSPECTABLE;
    METHOD(getPage,PdfDoc*,UINT32,PdfPage**);
    METHOD(count,PdfDoc*,UINT32*);
} DocVtbl;
struct PdfDoc {const DocVtbl *v;};
typedef struct {
    INSPECTABLE;
    void *renderDefault;
    METHOD(render,PdfPage*,RandomStream*,Options*,Action**);
    void *prepare,*index;
    METHOD(size,PdfPage*,PageSize*);
} PageVtbl;
struct PdfPage {const PageVtbl *v;};
typedef struct {
    INSPECTABLE;
    void *source,*putSource,*width;
    METHOD(putWidth,Options*,UINT32);
    void *height;
    METHOD(putHeight,Options*,UINT32);
} OptionsVtbl;
struct Options {const OptionsVtbl *v;};
typedef struct {
    INSPECTABLE;
    void *putCompleted,*completed;
    METHOD(results,Load*,PdfDoc**);
} LoadVtbl;
struct Load {const LoadVtbl *v;};
typedef struct {
    INSPECTABLE;
    void *putCompleted,*completed;
    METHOD(results,Action*);
} ActionVtbl;
struct Action {const ActionVtbl *v;};
typedef struct {
    INSPECTABLE;
    void *id;
    METHOD(status,Info*,INT32*);
    METHOD(error,Info*,HRESULT*);
    METHOD(cancel,Info*);
    METHOD(close,Info*);
} InfoVtbl;
struct Info {const InfoVtbl *v;};
#undef METHOD
#undef INSPECTABLE

static const GUID pdfStatics={0x433a0b5f,0xc007,0x4788,{0x90,0xf2,0x08,0x14,0x3d,0x92,0x25,0x99}};
static const GUID randomStream={0x905a0fe1,0xbc53,0x11df,{0x8c,0x49,0x00,0x1e,0x4f,0xc6,0x86,0xda}};
static const GUID asyncInfo={0x36,0,0,{0xc0,0,0,0,0,0,0,0x46}};
static int completed(IUnknown *operation){
    Info *info=NULL;
    if(FAILED(IUnknown_QueryInterface(operation,&asyncInfo,(void**)&info)))return 0;
    ULONGLONG deadline=GetTickCount64()+6500;
    INT32 state=0;
    while(SUCCEEDED(info->v->status(info,&state)) && !state && GetTickCount64()<deadline)Sleep(10);
#ifdef ABU_PDF_TEST
    if(state==3){
        HRESULT hr;
        if(SUCCEEDED(info->v->error(info,&hr)))PDF_TRACE(hr);
    }
#endif
    if(!state)info->v->cancel(info);
    IUnknown_Release((IUnknown*)info);
    return state==1;
}
static int renderPage(IStream *source,IStream *out,UINT32 number){
    const WCHAR name[]=L"Windows.Data.Pdf.PdfDocument", optionName[]=L"Windows.Data.Pdf.PdfPageRenderOptions";
    HSTRING docName=NULL,optsName=NULL;
    PdfStatics *factory=NULL;
    RandomStream *input=NULL,*output=NULL;
    PdfDoc *document=NULL;
    PdfPage *page=NULL;
    Options *options=NULL;
    Load *load=NULL;
    Action *render=NULL;
    typedef HRESULT(WINAPI *StreamFactory)(IStream*,int,REFIID,void**);
    HMODULE shcore=LoadLibraryExW(L"shcore.dll",NULL,LOAD_LIBRARY_SEARCH_SYSTEM32);
    if(!shcore)return 9;
    StreamFactory wrap=(StreamFactory)GetProcAddress(shcore,"CreateRandomAccessStreamOverStream");
    if(!wrap){FreeLibrary(shcore);return 9;}
    int error=10;
    UINT32 count=0;
    PageSize size={0};
    #define TRY(expr) do {HRESULT hr=(expr);if(FAILED(hr)){PDF_TRACE(hr);goto end;}error++;} while(0)
    TRY(WindowsCreateString(name,ARRAYSIZE(name)-1,&docName));
    TRY(WindowsCreateString(optionName,ARRAYSIZE(optionName)-1,&optsName));
    TRY(RoGetActivationFactory(docName,&pdfStatics,(void**)&factory));
    TRY(RoActivateInstance(optsName,(IInspectable**)&options));
    TRY(wrap(source,0,&randomStream,(void**)&input));
    TRY(wrap(out,0,&randomStream,(void**)&output));
    TRY(factory->v->load(factory,input,&load));
    if(!load || !completed((IUnknown*)load))goto end;
    TRY(load->v->results(load,&document));
    TRY(document->v->count(document,&count));
    if(number<1 || number>count)goto end;
    TRY(document->v->getPage(document,number-1,&page));
    TRY(page->v->size(page,&size));
    if(!(size.width>0 && size.width<=1000000 && size.height>0 && size.height<=1000000))goto end;
    float longest=size.width>size.height?size.width:size.height;
    UINT32 w=(UINT32)(1440*size.width/longest+0.5f),h=(UINT32)(1440*size.height/longest+0.5f);
    if(!w || !h || w>1440 || h>1440)goto end;
    TRY(options->v->putWidth(options,w));
    TRY(options->v->putHeight(options,h));
    TRY(page->v->render(page,output,options,&render));
    if(!render || !completed((IUnknown*)render))goto end;
    TRY(render->v->results(render));
    error=0;
end:
    #undef TRY
    #define DROP(p) do {if(p)IUnknown_Release((IUnknown*)(p));}while(0)
    DROP(render);DROP(page);DROP(document);DROP(load);DROP(options);DROP(factory);
    DROP(input);DROP(output);
    #undef DROP
    WindowsDeleteString(docName);WindowsDeleteString(optsName);
    FreeLibrary(shcore);
    return error;
}
