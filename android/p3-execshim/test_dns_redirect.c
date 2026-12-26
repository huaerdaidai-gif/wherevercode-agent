/* Host harness for execshim DNS redirect: build shim + this file,
 * run with LD_PRELOAD and P3_SANDBOX_DNS=127.0.0.1:<echo port>.
 * Sends UDP to 127.0.0.1:53 via sendto and via connect+send;
 * shim must redirect to echo server and rewrite reply source to 53. */
#include <arpa/inet.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <stdlib.h>
int main(int argc,char**argv){
 int echo=atoi(argv[1]); (void)echo;
 struct sockaddr_in dst={0}; dst.sin_family=AF_INET; dst.sin_port=htons(53);
 dst.sin_addr.s_addr=htonl(0x7f000001);
 int fd=socket(AF_INET,SOCK_DGRAM,0); struct timeval tv={2,0};
 setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof tv);
 if(sendto(fd,"ping",4,0,(struct sockaddr*)&dst,sizeof dst)!=4){perror("sendto");return 1;}
 char buf[64]; struct sockaddr_in src={0}; socklen_t sl=sizeof src;
 ssize_t n=recvfrom(fd,buf,sizeof buf,0,(struct sockaddr*)&src,&sl);
 if(n!=4||memcmp(buf,"ping",4)||ntohs(src.sin_port)!=53){printf("FAIL sendto n=%zd srcport=%d\n",n,ntohs(src.sin_port));return 1;}
 int fd2=socket(AF_INET,SOCK_DGRAM,0);
 setsockopt(fd2,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof tv);
 if(connect(fd2,(struct sockaddr*)&dst,sizeof dst)){perror("connect");return 1;}
 if(send(fd2,"pong",4,0)!=4){perror("send");return 1;}
 memset(&src,0,sizeof src); sl=sizeof src;
 n=recvfrom(fd2,buf,sizeof buf,0,(struct sockaddr*)&src,&sl);
 if(n!=4||memcmp(buf,"pong",4)||ntohs(src.sin_port)!=53){printf("FAIL connect n=%zd srcport=%d\n",n,ntohs(src.sin_port));return 1;}
 printf("PASS dns redirect sendto+connect, reply source rewritten to 53\n"); return 0;
}
