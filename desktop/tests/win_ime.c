/* Native boundary regression. Real USER32 dispatch, synthetic IME messages.
   No global hooks, keyboard injection, accounts or external processes. */
#include "../native.c"
#include "../password.c"
#include <stdio.h>
#include <richedit.h>

static int cancel, delivered;
static LRESULT CALLBACK observe(HWND w,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR data){
    if((msg==WM_COMMAND && LOWORD(wp)==IDCANCEL) || msg==WM_CLOSE)cancel++;
    if(msg==WM_KEYDOWN && wp==VK_ESCAPE)delivered++;
    return DefSubclassProc(w,msg,wp,lp);
}

static int escape(HWND edit,int repeat){
    MSG m;
    PostMessageW(edit,WM_KEYDOWN,VK_ESCAPE,1L|(repeat?0x40000000L:0));
    if(!PeekMessageW(&m,edit,WM_KEYDOWN,WM_KEYDOWN,PM_REMOVE))return -1;
    if(!IsDialogMessageW(root,&m)){
        TranslateMessage(&m);
        DispatchMessageW(&m);
    }
    for(int i=0;i<64 && PeekMessageW(&m,NULL,0,0,PM_REMOVE);i++){
        if(!IsDialogMessageW(root,&m))DispatchMessageW(&m);
    }
    return abuCommand();
}

#define CHECK(ok) do {if(!(ok)){fprintf(stderr,"line %d: %s (IDCANCEL/close=%d editEsc=%d)\n",__LINE__,#ok,cancel,delivered);return 1;}}while(0)

/* Same class, styles and preparation messages as Leaf's read-only document.
   A normal Edit or writable RichEdit must not acquire the reading style. */
static int document(HWND parent, HWND edit) {
    HMODULE dll=LoadLibraryExW(L"msftedit.dll",NULL,LOAD_LIBRARY_SEARCH_SYSTEM32);
    CHECK(dll);
    LONG ordinary=GetWindowLongW(edit,GWL_STYLE);
    DWORD flags=WS_CHILD|WS_CLIPSIBLINGS|WS_TABSTOP|WS_BORDER|WS_VSCROLL|0x114c;
    for(int ro=0;ro<=1;ro++){
        HWND w=CreateWindowW(L"RICHEDIT50W",L"",flags|(ro?ES_READONLY:0),
                             0,0,320,120,parent,NULL,NULL,NULL);
        CHECK(w);
        LONG style=GetWindowLongW(w,GWL_STYLE),ex=GetWindowLongW(w,GWL_EXSTYLE);
        SendMessageW(w,EM_AUTOURLDETECT,0,0);
        SendMessageW(w,EM_SETREADONLY,FALSE,0);
        SendMessageW(w,EM_REPLACESEL,TRUE,(LPARAM)L"abc");
        if(ro)SendMessageW(w,EM_SETREADONLY,TRUE,0);
        abuPaper(0x202025);
        SendMessageW(w,EM_SETBKGNDCOLOR,FALSE,RGB(28,35,45));
        SendMessageW(w,EM_SETSEL,0,3);
        CHARFORMAT2W fmt={0};fmt.cbSize=sizeof(fmt);
        fmt.dwMask=CFM_SIZE|CFM_BOLD;fmt.dwEffects=CFE_BOLD;fmt.yHeight=200;
        CHECK(SendMessageW(w,EM_SETCHARFORMAT,SCF_SELECTION,(LPARAM)&fmt));
        SendMessageW(w,EM_GETCHARFORMAT,SCF_SELECTION,(LPARAM)&fmt);
        LONG now=GetWindowLongW(w,GWL_STYLE),nx=GetWindowLongW(w,GWL_EXSTYLE);
        printf("readonly=%d style=%08lx ex=%08lx => %08lx %08lx twips=%ld\n",
               ro,style,ex,now,nx,fmt.yHeight);
        CHECK((fmt.dwEffects&CFE_BOLD) && (now&WS_TABSTOP));
        if(ro){
            HIGHCONTRASTW hc={sizeof(hc)};
            CHECK(SystemParametersInfoW(SPI_GETHIGHCONTRAST,sizeof(hc),&hc,0));
            if(!(hc.dwFlags&HCF_HIGHCONTRASTON)){
                CHECK(!(now&WS_BORDER) && !(nx&WS_EX_CLIENTEDGE));
                CHECK(fmt.yHeight>=220 && fmt.yHeight<=230);
                CHECK(SendMessageW(w,EM_SETBKGNDCOLOR,FALSE,0)==RGB(32,32,37));
                ShowWindow(w,SW_SHOWNA);
                ShowWindow(parent,SW_SHOWNORMAL);
                SetFocus(w);
                CHECK(GetFocus()==w && (GetWindowLongW(w,GWL_STYLE)&WS_BORDER));
                printf("focused style=%08lx ex=%08lx\n",GetWindowLongW(w,GWL_STYLE),GetWindowLongW(w,GWL_EXSTYLE));
                CHECK(!(GetWindowLongW(w,GWL_EXSTYLE)&WS_EX_CLIENTEDGE));
                SetFocus(edit);
                CHECK(!(GetWindowLongW(w,GWL_STYLE)&WS_BORDER));
                CHECK(!(GetWindowLongW(w,GWL_EXSTYLE)&WS_EX_CLIENTEDGE));
                CHECK(SendMessageW(w,EM_GETSEL,0,0)==MAKELONG(0,3));
            }
            CHECK((now&ES_READONLY) && GetWindowLongW(edit,GWL_STYLE)==ordinary);
        }else CHECK((now&WS_BORDER)==(style&WS_BORDER) && nx==ex && fmt.yHeight==200);
        DestroyWindow(w);
    }
    FreeLibrary(dll);
    return 0;
}

int main(void){
    CHECK(installMask());
    HWND parent=CreateWindowW(L"Static",L"Abu IME regression",WS_OVERLAPPEDWINDOW,
                              0,0,360,180,NULL,NULL,NULL,NULL);
    HWND panel=CreateWindowExW(WS_EX_CONTROLPARENT,L"Static",L"",WS_CHILD|WS_VISIBLE,
                               0,0,340,130,parent,(HMENU)2,NULL,NULL);
    DWORD style=WS_CHILD|WS_VISIBLE|WS_CLIPSIBLINGS|WS_TABSTOP|ES_MULTILINE|
                ES_AUTOVSCROLL|ES_WANTRETURN|WS_VSCROLL;
    HWND edit=CreateWindowW(L"Edit",L"next",style,
                            0,0,155,60,panel,(HMENU)63,NULL,NULL);
    HWND other=CreateWindowW(L"Edit",L"",WS_CHILD|WS_VISIBLE|ES_MULTILINE,
                             160,0,155,60,parent,(HMENU)64,NULL,NULL);
    HWND button=CreateWindowW(L"Button",L"Abu \u00b7 \u83dc\u5355",WS_CHILD|WS_VISIBLE,
                              0,70,130,32,parent,(HMENU)9,NULL,NULL);
    CHECK(parent && edit && other && button);
    SendMessageW(edit,EM_SETCUEBANNER,0,(LPARAM)L"compose");
    CHECK(root==parent && keys);
    CHECK(document(parent,edit)==0);
    CHECK(SetWindowSubclass(parent,observe,77,0) && SetWindowSubclass(panel,observe,77,0) &&
          SetWindowSubclass(edit,observe,77,0));
    ShowWindow(parent,SW_SHOWNORMAL);
    SetFocus(edit);
    abuComposer(1,1);
    abuCommand();
    CHECK(GetFocus()==edit);
    SendMessageW(edit,WM_IME_STARTCOMPOSITION,0,0);
    CHECK(ime==edit && escape(edit,0)==0);
    CHECK(cancel==0 && delivered==0 && GetFocus()==edit && IsWindow(edit));
    CHECK(escape(edit,1)==0 && cancel==0 && delivered==0);
    SendMessageW(other,WM_IME_ENDCOMPOSITION,0,0);
    CHECK(ime==edit);
    SendMessageW(edit,WM_IME_ENDCOMPOSITION,0,0);
    CHECK(!ime && escape(edit,1)==0 && cancel==0);
    SendMessageW(edit,EM_SETSEL,4,4);
    SendMessageW(edit,WM_CHAR,L'q',0);
    wchar_t text[16];
    CHECK(GetWindowTextW(edit,text,16)==5 && !wcscmp(text,L"nextq"));
    CHECK(escape(edit,0)==EDIT_ESCAPE && escape(edit,1)==0 && cancel==0);
    /* Busy navigation disables the command bridge, not the editor. */
    EnableWindow(button,FALSE);
    CHECK(escape(edit,0)==0 && !cancel && !delivered);
    CHECK(escape(edit,1)==0 && !cancel && IsWindow(panel) && GetFocus()==edit);
    EnableWindow(button,TRUE);
    abuComposer(0,1);
    CHECK(escape(edit,0)==BACK && !cancel && !delivered);
    ShowWindow(button,SW_HIDE);
    CHECK(escape(edit,0)==0 && !cancel && !delivered && IsWindow(panel));
    abuComposer(1,1);
    CHECK(escape(edit,0)==0 && !cancel && !delivered && GetFocus()==edit);
    ShowWindow(button,SW_SHOWNA);
    CHECK(escape(edit,0)==EDIT_ESCAPE && !cancel && !delivered);
    SendMessageW(edit,WM_IME_STARTCOMPOSITION,0,0);
    SetFocus(other);
    CHECK(ime==NULL && escape(other,0)==EDIT_ESCAPE);
    SendMessageW(other,WM_IME_STARTCOMPOSITION,0,0);
    DestroyWindow(other);
    CHECK(!ime && !cancel);
    /* Leaf installs cue banners before it presents a new dialog page. */
    HWND search=CreateWindowW(L"Edit",L"",WS_CHILD|WS_TABSTOP,0,90,160,30,parent,(HMENU)70,NULL,NULL);
    CHECK(search);
    SetFocus(panel);
    SendMessageW(search,EM_SETCUEBANNER,0,(LPARAM)L"\u8f93\u5165\u5173\u952e\u8bcd\u5e76\u6309\u56de\u8f66");
    ShowWindow(search,SW_SHOWNA);
    MSG event;
    for(int i=0;i<64 && PeekMessageW(&event,NULL,0,0,PM_REMOVE);i++)DispatchMessageW(&event);
    CHECK(GetFocus()==search);
    SetFocus(edit);
    SendMessageW(search,EM_SETCUEBANNER,0,(LPARAM)L"other");
    for(int i=0;i<64 && PeekMessageW(&event,NULL,0,0,PM_REMOVE);i++)DispatchMessageW(&event);
    CHECK(GetFocus()==edit && !cancel);
    DestroyWindow(parent);
    removeMask();
    puts("IME Esc isolated from dialog and default Edit; held key, nextq, ordinary Esc, disabled/missing menu, non-composer, focus loss, search presentation and teardown OK");
    return 0;
}
