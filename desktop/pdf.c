/* Single-page conversion owns no credentials, files on disk, or application
   state. The network worker checks cancellation between bounded polls. */
#define _GNU_SOURCE
#ifdef _WIN32
#define _WIN32_WINNT 0x0A00
#endif
#include <stdint.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#define LIMIT (512*1024)
#define MAX_PDF (32*1024*1024)
#ifdef _WIN32
#define COBJMACROS
#include <windows.h>
#include <objidl.h>
#include <roapi.h>
#include <winstring.h>
#include <wchar.h>
#ifdef ABU_PDF_TEST
/* Only the test child writes this numeric diagnostic. No paths or file data. */
static DWORD *pdfDetail;
#define PDF_TRACE(value) (*pdfDetail=(DWORD)(value))
#else
#define PDF_TRACE(value) ((void)0)
#endif
/* WinRT projection wraps the in-memory IStream with the system ShCore export. */
#include "pdf_winrt.h"

typedef struct {
    wchar_t path[8192];
    DWORD page,size;
    UINT32 pageCount;
#ifdef ABU_PDF_TEST
    DWORD detail;
#endif
    BYTE pixels[LIMIT];
} Shared;

static int localFile(wchar_t *path,IStream **input){
    if(!path[0] || path[1]!=L':' || path[2]!=L'\\' || wcschr(path+2,L':') ||
       wcschr(path,L'/') || wcslen(path)>=MAX_PATH)return 0;
    wchar_t root[]={path[0],L':',L'\\',0},drive[]={path[0],L':',0},dev[512],actual[512];
    PDF_TRACE(__LINE__);
    if(!QueryDosDeviceW(drive,dev,512) || wcsncmp(dev,L"\\Device\\HarddiskVolume",22) ||
       GetDriveTypeW(root)!=DRIVE_FIXED)return 0;
    PDF_TRACE(__LINE__);
    for(wchar_t *start=path+3,*p=start;;p++){
        if(*p && *p!=L'\\')continue;
        if(p==start || p[-1]==L'.' || p[-1]==L' ')return 0;
        wchar_t sep=*p;*p=0;
        DWORD a=GetFileAttributesW(path);
        *p=sep;
        if(a==INVALID_FILE_ATTRIBUTES || a&(FILE_ATTRIBUTE_REPARSE_POINT|FILE_ATTRIBUTE_OFFLINE))return 0;
        if(!sep)break;
        start=p+1;
    }
    PDF_TRACE(__LINE__);
    HANDLE f=CreateFileW(path,GENERIC_READ,FILE_SHARE_READ,NULL,OPEN_EXISTING,
                         FILE_FLAG_OPEN_REPARSE_POINT|FILE_FLAG_SEQUENTIAL_SCAN,NULL);
    if(f==INVALID_HANDLE_VALUE)return 0;
    PDF_TRACE(__LINE__);
    DWORD n=GetFinalPathNameByHandleW(f,actual,512,FILE_NAME_NORMALIZED);
    BY_HANDLE_FILE_INFORMATION info;
    int ok=n>4 && n<512 && !_wcsicmp(path,actual+4) && GetFileType(f)==FILE_TYPE_DISK &&
        GetFileInformationByHandle(f,&info) && info.nNumberOfLinks==1 &&
        !(info.dwFileAttributes&(FILE_ATTRIBUTE_DIRECTORY|FILE_ATTRIBUTE_REPARSE_POINT)) &&
        !info.nFileSizeHigh && info.nFileSizeLow>=5 && info.nFileSizeLow<=MAX_PDF &&
        SUCCEEDED(CreateStreamOnHGlobal(NULL,TRUE,input));
    BYTE buf[65536];DWORD left=ok?info.nFileSizeLow:0;
    if(ok)PDF_TRACE(__LINE__);
    while(left){
        DWORD count,written;
        if(!ReadFile(f,buf,left>sizeof buf?sizeof buf:left,&count,NULL) || !count ||
           (left==info.nFileSizeLow && (count<5 || memcmp(buf,"%PDF-",5))) ||
           FAILED(IStream_Write(*input,buf,count,&written)) || written!=count){ok=0;break;}
        left-=count;
    }
    CloseHandle(f);
    return ok && SUCCEEDED(IStream_Seek(*input,(LARGE_INTEGER){0},STREAM_SEEK_SET,NULL));
}

int abuPdfChild(const char *id){
    char *end;
    HANDLE map=(HANDLE)(uintptr_t)strtoull(id,&end,10);
    if(!map || *end)return 1;
    Shared *s=MapViewOfFile(map,FILE_MAP_ALL_ACCESS,0,0,sizeof(Shared));
    if(!s || s->path[8191] || !s->page || s->page>9999)return 2;
    IStream *input=NULL,*output=NULL;
#ifdef ABU_PDF_TEST
    pdfDetail=&s->detail;
#endif
    HRESULT init=RoInitialize(RO_INIT_MULTITHREADED);
    if(FAILED(init)){PDF_TRACE(init);return 3;}
    int code=4;
    if(localFile(s->path,&input) && SUCCEEDED(CreateStreamOnHGlobal(NULL,TRUE,&output))){
        PDF_TRACE(0);
        code=renderPage(input,output,s->page,&s->pageCount);
        STATSTG stat; ULONG n;
        if(!code){
            code=5;
            if(SUCCEEDED(IStream_Stat(output,&stat,STATFLAG_NONAME)) &&
               stat.cbSize.QuadPart>0 && stat.cbSize.QuadPart<=LIMIT &&
               SUCCEEDED(IStream_Seek(output,(LARGE_INTEGER){0},STREAM_SEEK_SET,NULL)) &&
               SUCCEEDED(IStream_Read(output,s->pixels,stat.cbSize.LowPart,&n)) &&
               n==stat.cbSize.LowPart){s->size=n;code=0;}
        }
    }
    if(output)IStream_Release(output);
    if(input)IStream_Release(input);
    RoUninitialize();
    UnmapViewOfFile(s);CloseHandle(map);
    return code;
}

typedef struct {HANDLE process,group,map;Shared *data;ULONGLONG end;} Render;

void abuPdfClose(Render *r){
    if(!r)return;
    if(r->group)CloseHandle(r->group); /* KILL_ON_JOB_CLOSE, even on loss of owner */
    if(r->process){
        if(WaitForSingleObject(r->process,0)!=WAIT_OBJECT_0){
            TerminateProcess(r->process,1);
            WaitForSingleObject(r->process,1000);
        }
        CloseHandle(r->process);
    }
    if(r->data)UnmapViewOfFile(r->data);
    if(r->map)CloseHandle(r->map);
    free(r);
}
Render *abuPdfStart(const char *path,int page){
    Render *r=calloc(1,sizeof *r);
    if(!r)return NULL;
    SECURITY_ATTRIBUTES sa={sizeof sa,NULL,TRUE};
    STARTUPINFOEXW info={0};info.StartupInfo.cb=sizeof info;
    PROCESS_INFORMATION pi={0};
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits={0};
    limits.BasicLimitInformation.LimitFlags=JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE|JOB_OBJECT_LIMIT_PROCESS_MEMORY;
    limits.ProcessMemoryLimit=384*1024*1024;
    r->end=GetTickCount64()+8000;
    r->group=CreateJobObjectW(NULL,NULL);
    if(!r->group || !SetInformationJobObject(r->group,JobObjectExtendedLimitInformation,&limits,sizeof limits))goto fail;
    r->map=CreateFileMappingW(INVALID_HANDLE_VALUE,&sa,PAGE_READWRITE,0,sizeof(Shared),NULL);
    if(!r->map || !(r->data=MapViewOfFile(r->map,FILE_MAP_ALL_ACCESS,0,0,sizeof(Shared))))goto fail;
    if(!MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,path,-1,r->data->path,8192))goto fail;
    r->data->page=page;
    wchar_t app[32768],cmd[96];
    DWORD n=GetModuleFileNameW(NULL,app,32768);
    if(!n || n>=32768)goto fail;
    swprintf(cmd,96,L"abu --render-page %llu",(unsigned long long)(uintptr_t)r->map);
    SIZE_T bytes=0;
    InitializeProcThreadAttributeList(NULL,1,0,&bytes);
    info.lpAttributeList=malloc(bytes);
    if(!info.lpAttributeList || !InitializeProcThreadAttributeList(info.lpAttributeList,1,0,&bytes)){
        free(info.lpAttributeList);goto fail;
    }
    BOOL started=UpdateProcThreadAttribute(info.lpAttributeList,0,PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                    &r->map,sizeof(HANDLE),NULL,NULL) &&
        CreateProcessW(app,cmd,NULL,NULL,TRUE,CREATE_NO_WINDOW|CREATE_SUSPENDED|EXTENDED_STARTUPINFO_PRESENT,
                       NULL,NULL,&info.StartupInfo,&pi);
    DeleteProcThreadAttributeList(info.lpAttributeList);free(info.lpAttributeList);
    if(!started)goto fail;
    r->process=pi.hProcess;
    BOOL ready=AssignProcessToJobObject(r->group,r->process) && ResumeThread(pi.hThread)!=(DWORD)-1;
    CloseHandle(pi.hThread);
    if(ready)return r;
fail:
    abuPdfClose(r);return NULL;
}
int abuPdfPoll(Render *r,void *dest,int *pages){
    if(GetTickCount64()>=r->end)return -1;
    DWORD state=WaitForSingleObject(r->process,25),code;
    if(state==WAIT_TIMEOUT)return 0;
    if(state!=WAIT_OBJECT_0 || !GetExitCodeProcess(r->process,&code))return -1;
#ifdef ABU_PDF_TEST
    if(code)fprintf(stderr,"PDF child exit=%lu detail (path line or HRESULT)=0x%08lx\n",
                    code,r->data->detail);
#endif
    if(code || !r->data->size || r->data->size>LIMIT)return -1;
    if(r->data->pageCount<=INT_MAX)*pages=(int)r->data->pageCount;
    memcpy(dest,r->data->pixels,r->data->size);return r->data->size;
}
#else
#include <unistd.h>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <sys/wait.h>
#include <linux/openat2.h>
#include <linux/magic.h>
#include <signal.h>
#include <time.h>
#include <fcntl.h>
#include <spawn.h>
#include <errno.h>
#include <poll.h>

typedef struct {pid_t pid;int fd,size;int64_t end;} Render;
static int64_t millis(void){
    struct timespec ts;clock_gettime(CLOCK_MONOTONIC,&ts);
    return ts.tv_sec*1000+ts.tv_nsec/1000000;
}
void abuPdfClose(Render *r){
    if(r->pid>0){
        kill(r->pid,SIGKILL);
        while(waitpid(r->pid,NULL,0)<0 && errno==EINTR){}
    }
    close(r->fd);free(r);
}
Render *abuPdfStart(const char *path,int page){
    if(path[0]!='/' || path[1]=='/' || page<0 || page>9999)return NULL;
    struct open_how how={.flags=O_RDONLY|O_CLOEXEC|O_NONBLOCK,.resolve=RESOLVE_NO_SYMLINKS};
    int input=syscall(SYS_openat2,AT_FDCWD,path,&how,sizeof how);
    if(input<0)return NULL;
    struct stat st;struct statfs fs;
    char signature[5],number[12];int output[2];
    if(input<3 || fstat(input,&st) || !S_ISREG(st.st_mode) || st.st_nlink!=1 ||
       st.st_size<5 || st.st_size>MAX_PDF || fstatfs(input,&fs) ||
       (fs.f_type!=EXT4_SUPER_MAGIC && fs.f_type!=BTRFS_SUPER_MAGIC && fs.f_type!=TMPFS_MAGIC &&
        fs.f_type!=XFS_SUPER_MAGIC && fs.f_type!=OVERLAYFS_SUPER_MAGIC && fs.f_type!=F2FS_SUPER_MAGIC) ||
       pread(input,signature,5,0)!=5 || memcmp(signature,"%PDF-",5) || pipe2(output,O_CLOEXEC)){
        close(input);return NULL;
    }
    snprintf(number,sizeof number,"%d",page);
    char *args[]={"/usr/bin/pdftoppm","-f",number,"-l",number,"-singlefile","-scale-to","1440",
                  "-jpeg","-jpegopt","quality=82","-",NULL};
    char *info[]={"/usr/bin/pdfinfo","-",NULL};
    char **command=page?args:info;
    char *env[]={"LC_ALL=C","HOME=/nonexistent",NULL};
    Render *r=calloc(1,sizeof *r);
    posix_spawn_file_actions_t actions;
    int ok=0;
    if(r && output[0]>=3 && !posix_spawn_file_actions_init(&actions)){
        ok=fcntl(output[0],F_SETFL,O_NONBLOCK)==0 &&
           !posix_spawn_file_actions_adddup2(&actions,input,0) &&
           !posix_spawn_file_actions_adddup2(&actions,output[1],1) &&
           !posix_spawn_file_actions_addopen(&actions,2,"/dev/null",O_WRONLY,0) &&
           !posix_spawn_file_actions_addclosefrom_np(&actions,3) &&
           !posix_spawn(&r->pid,command[0],&actions,NULL,command,env);
        posix_spawn_file_actions_destroy(&actions);
    }
    close(input);close(output[1]);
    if(!ok){close(output[0]);free(r);return NULL;}
    r->fd=output[0];r->end=millis()+8000;return r;
}
int abuPdfPoll(Render *r,void *dest,int *pages){
    (void)pages;
    if(millis()>=r->end)return -1;
    struct pollfd p={r->fd,POLLIN,0};
    int ready=poll(&p,1,25);
    if(!ready || (ready<0 && errno==EINTR))return 0;
    if(ready<0)return -1;
    char extra;
    ssize_t n=r->size==LIMIT?read(r->fd,&extra,1):read(r->fd,(char*)dest+r->size,LIMIT-r->size);
    if(n<0)return errno==EINTR || errno==EAGAIN?0:-1;
    if(n){r->size+=n;return r->size>LIMIT?-1:0;}
    int status;
    pid_t done=waitpid(r->pid,&status,WNOHANG);
    if(!done || (done<0 && errno==EINTR)){usleep(10000);return 0;}
    r->pid=0;
    return done>0 && WIFEXITED(status) && WEXITSTATUS(status)==0 && r->size?r->size:-1;
}
#endif
