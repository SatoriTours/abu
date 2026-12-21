## Process lifetime only. A second launch never reads, clears or writes the vault.
var ownsProfile*:bool
when defined(windows):
  import std/[os,widestrs]
  proc createFile(name:WideCString,access,share:uint32,attrs:pointer,mode,flags:uint32,
                  templateFile:pointer):pointer {.stdcall,importc:"CreateFileW",dynlib:"kernel32".}
  proc acquireProfile*():bool =
    if ownsProfile:return true
    try:
      let folder=getConfigDir() / "AbuDesktop"
      if not folder.isAbsolute:return false
      createDir(folder)
      let path=newWideCString(folder / "session.lock")
      # Exclusive handle, no inheritance or writes; Windows closes it on exit.
      let handle=createFile(path,0x80000000'u32,0,nil,4,0x00200080,nil)
      ownsProfile=handle!=cast[pointer](-1)
    except OSError:discard
    ownsProfile
else:
  {.emit:"""
  #include <sys/socket.h>
  #include <sys/un.h>
  #include <unistd.h>
  #include <stdio.h>
  static int abuReserve(void) {
    struct sockaddr_un a={0};
    a.sun_family=AF_UNIX;
    snprintf(a.sun_path+1,sizeof(a.sun_path)-1,"local.abu.desktop.%u",(unsigned)getuid());
    int fd=socket(AF_UNIX,SOCK_DGRAM|SOCK_CLOEXEC,0);
    if(fd<0)return 0;
    if(!bind(fd,(struct sockaddr*)&a,sizeof a))return 1;
    close(fd);
    return 0;
  }
  """.}
  proc abuReserve():cint {.importc,nodecl.}
  proc acquireProfile*():bool =
    if not ownsProfile:ownsProfile=abuReserve()!=0
    ownsProfile
