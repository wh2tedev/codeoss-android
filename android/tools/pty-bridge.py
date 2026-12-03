# Gives a program a pseudo-terminal. Used by the node-pty replacement because node-pty's native module
# is not built for Android. Protocol: stdin/stdout carry the terminal data; fd 3 receives control lines:
#   "R <cols> <rows>"  resize      "K <signal>"  send a signal to the program
# usage: pty-bridge.py <cols> <rows> <program> [args...]
import errno
import fcntl
import os
import pty
import select
import signal
import struct
import sys
import termios


def main():
    cols, rows = int(sys.argv[1]), int(sys.argv[2])
    argv = sys.argv[3:]
    pid, fd = pty.fork()
    if pid == 0:
        try:
            os.execvp(argv[0], argv)
        except OSError as e:
            os.write(2, ("cannot start %s: %s\r\n" % (argv[0], e.strerror)).encode())
            os._exit(127)

    def resize(c, r):
        try:
            fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack('HHHH', r, c, 0, 0))
        except OSError:
            pass

    resize(cols, rows)
    inputs = [0, fd, 3]
    ctl = b''
    while fd in inputs:
        try:
            ready, _, _ = select.select(inputs, [], [])
        except InterruptedError:
            continue
        for r in ready:
            if r == fd:
                try:
                    data = os.read(fd, 65536)
                except OSError:
                    data = b''
                if not data:
                    inputs.remove(fd)
                    break
                view = memoryview(data)
                while view:
                    view = view[os.write(1, view):]
            elif r == 0:
                data = os.read(0, 65536)
                if not data:
                    inputs.remove(0)
                    continue
                view = memoryview(data)
                while view:
                    try:
                        view = view[os.write(fd, view):]
                    except OSError:
                        break
            else:
                data = os.read(3, 4096)
                if not data:
                    inputs.remove(3)
                    continue
                ctl += data
                while b'\n' in ctl:
                    line, ctl = ctl.split(b'\n', 1)
                    parts = line.split()
                    if parts[:1] == [b'R'] and len(parts) == 3:
                        resize(int(parts[1]), int(parts[2]))
                    elif parts[:1] == [b'K'] and len(parts) == 2:
                        try:
                            os.kill(pid, int(parts[1]))
                        except OSError:
                            pass
    try:
        _, status = os.waitpid(pid, 0)
    except ChildProcessError:
        status = 0
    if os.WIFSIGNALED(status):
        sys.exit(128 + os.WTERMSIG(status))
    sys.exit(os.WEXITSTATUS(status))


main()
