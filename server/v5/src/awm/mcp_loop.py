"""Bounded read-only supervision loop. No wake or mutation authority."""
from .mcp_run import run_cycle

def supervise_loop(project,state_dir,transports,stop,report,interval=600,max_cycles=144):
    if type(interval) is not int or not 1<=interval<=3600 or type(max_cycles) is not int or not 1<=max_cycles<=1440:
        raise ValueError('invalid loop bounds')
    transports=tuple(transports)
    for _ in range(max_cycles):
        if stop.is_set(): return 'stopped'
        try:
            result=run_cycle(project,state_dir,transports)
        except PermissionError:
            report({'state':'authorization_denied'}); return 'authorization_denied'
        except (ValueError,OSError) as exc:
            report({'state':'blocked','error':type(exc).__name__}); return 'blocked'
        report(result)
        if stop.wait(interval): return 'stopped'
    return 'cycle_limit'

def main():
    import argparse, json, os, signal, threading, time
    from pathlib import Path
    from .mcp_transport import ReadTransport
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('project','state-dir','endpoint'): parser.add_argument('--'+name,required=True)
    parser.add_argument('--interval',type=int,default=600)
    parser.add_argument('--max-cycles',type=int,default=144)
    args=parser.parse_args()
    token=os.environ.get('V5_MCP_TOKEN')
    if not token: parser.error('V5_MCP_TOKEN required')
    directory=Path(args.state_dir); directory.mkdir(mode=0o700,parents=True,exist_ok=True)
    if directory.is_symlink() or directory.stat().st_mode & 0o077: raise PermissionError('private state directory required')
    stop=threading.Event()
    for sig in (signal.SIGINT,signal.SIGTERM): signal.signal(sig,lambda *_:stop.set())
    def report(result):
        fd=os.open(directory/'supervision.jsonl',os.O_WRONLY|os.O_CREAT|os.O_APPEND|os.O_NOFOLLOW,0o600)
        with os.fdopen(fd,'a') as f:
            f.write(json.dumps(dict(result,at=time.time()))+'\n'); f.flush(); os.fsync(f.fileno())
    outcome=supervise_loop(args.project,directory,[ReadTransport(args.endpoint,token)],stop,report,args.interval,args.max_cycles)
    report({'state':outcome,'terminal':True})
    return 0 if outcome in ('stopped','cycle_limit') else 1

if __name__=='__main__':
    raise SystemExit(main())
