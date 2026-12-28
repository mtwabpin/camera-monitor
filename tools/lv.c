// Reads the live picture of a Sony camera in PC Remote mode and counts pictures. Reads only; no property is set.
#include <libusb.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <time.h>
static libusb_device_handle *h; static uint8_t in, out; static uint32_t tid; static uint8_t *buf; enum { CAP = 4<<20 };
static double now(void){ struct timespec t; clock_gettime(CLOCK_MONOTONIC,&t); return t.tv_sec+t.tv_nsec/1e9; }
static uint32_t u32(const uint8_t*p){ return p[0]|p[1]<<8|p[2]<<16|(uint32_t)p[3]<<24; }
static uint16_t u16(const uint8_t*p){ return p[0]|p[1]<<8; }
// One command; data (if any) ends in buf+12, *len is its size. Returns the response code.
static int op(uint16_t code,int n,const uint32_t*par,uint32_t*len){
  uint8_t c[32]; uint32_t l=12+4*n; int got; if(len)*len=0;
  c[0]=l;c[1]=c[2]=c[3]=0;c[4]=1;c[5]=0;c[6]=code;c[7]=code>>8; uint32_t t=(code==0x1002)?0:++tid; memcpy(c+8,&t,4);
  for(int i=0;i<n;i++) memcpy(c+12+4*i,par+i,4);
  int r=libusb_bulk_transfer(h,out,c,l,&got,2000); if(r) return -100+r;
  static uint8_t resp[1024];
  for(;;){
    r=libusb_bulk_transfer(h,in,buf,CAP,&got,3000); if(r) return -200+r; if(got<12) continue;
    if(u16(buf+4)==3) return u16(buf+6);
    if(u16(buf+4)!=2) return -300;
    uint32_t total=u32(buf); uint32_t have=got;
    while(have<total){ r=libusb_bulk_transfer(h,in,buf+have,CAP-have,&got,3000); if(r) return -400+r; have+=got; }
    if(len)*len=total-12;
    do { r=libusb_bulk_transfer(h,in,resp,sizeof resp,&got,3000); if(r) return -500+r; } while(got<12);
    return u16(resp+6);
  }
}
int main(int argc,char**argv){
  double secs=argc>1?atof(argv[1]):10; int gap=argc>2?atoi(argv[2]):2000; buf=malloc(CAP);
  libusb_init(NULL); h=libusb_open_device_with_vid_pid(NULL,0x054c,0x0d10); if(!h){puts("camera not found");return 1;}
  struct libusb_config_descriptor*cd; libusb_get_active_config_descriptor(libusb_get_device(h),&cd);
  const struct libusb_interface_descriptor*id=&cd->interface[0].altsetting[0];
  for(int i=0;i<id->bNumEndpoints;i++){ const struct libusb_endpoint_descriptor*e=&id->endpoint[i]; if((e->bmAttributes&3)==2){ if(e->bEndpointAddress&0x80) in=e->bEndpointAddress; else out=e->bEndpointAddress; } }
  int r=libusb_claim_interface(h,0); if(r){printf("claim %d\n",r);return 1;}
  uint32_t one[]={1}, c1[]={1,0,0}, c2[]={2,0,0}, c3[]={3,0,0}, v[]={0xc8}, lv[]={0xffffc002}; uint32_t len;
  double t0=now();
  printf("open %04x", op(0x1002,1,one,&len)); printf(" connect1 %04x", op(0x9201,3,c1,&len)); printf(" connect2 %04x", op(0x9201,3,c2,&len));
  printf(" info %04x", op(0x9202,1,v,&len)); printf(" (%u bytes)", len); printf(" connect3 %04x\n", op(0x9201,3,c3,&len));
  double start=now(), first=0, last=0; int ok=0,denied=0,other=0,uniq=0,lastother=0; uint64_t prev=0; static double iv[20000]; double tx=0;
  while(now()-start<secs){
    double a=now(); r=op(0x1009,1,lv,&len); double b=now();
    if(r==0x2001 && len>8){ uint8_t*d=buf+12; uint32_t o=u32(d), s=u32(d+4); if(o+s>len||d[o]!=0xff||d[o+1]!=0xd8){other++;continue;}
      ok++; tx+=b-a; uint64_t x=1469598103934665603ull; for(uint32_t i=0;i<s;i++){x^=d[o+i];x*=1099511628211ull;}
      if(x!=prev){ if(!first) first=b; else iv[uniq-1]=b-last; last=b; uniq++; prev=x; } }
    else if(r==0x200f) denied++; else { other++; lastother=r; if(r<0) break; }
    if(gap){ struct timespec z={0,gap*1000L}; nanosleep(&z,NULL); }
  }
  op(0x1003,0,NULL,NULL); libusb_release_interface(h,0); libusb_close(h);
  if(uniq<2){ printf("ok=%d uniq=%d denied=%d other=%d last=%04x\n",ok,uniq,denied,other,lastother); return 1; }
  int n=uniq-1; for(int i=1;i<n;i++){ double k=iv[i]; int j=i-1; while(j>=0&&iv[j]>k){iv[j+1]=iv[j];j--;} iv[j+1]=k; }
  printf("first picture after %.2f s\n", first-t0);
  printf("answers=%d different=%d too_early=%d other=%d(%04x) -> %.1f pictures/s\n",ok,uniq,denied,other,lastother,n/(last-first));
  printf("time between pictures ms: median %.0f, 95%% %.0f, longest %.0f; one answer takes %.1f ms\n",iv[n/2]*1e3,iv[(int)(n*.95)]*1e3,iv[n-1]*1e3,tx/ok*1e3);
}
