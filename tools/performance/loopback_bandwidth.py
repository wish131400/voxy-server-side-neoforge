"""Windows IPv4 loopback TCP payload sampler. Requires psutil and EStats access."""
import argparse
import csv
import ctypes as c
import math
import socket
import time
from contextlib import contextmanager
from datetime import datetime, timezone

import psutil

api = c.WinDLL('iphlpapi')
HOST = '127.0.0.1'
ADDR = int.from_bytes(socket.inet_aton(HOST), 'little')
DATA = 1  # TcpConnectionEstatsData


class Data(c.Structure):
    _fields_ = [('sent', c.c_uint64), ('segments', c.c_uint64), ('received', c.c_uint64),
                ('remaining_v0', c.c_byte * 72)]


def check(code):
    if code:
        raise c.WinError(code)


@contextmanager
def measure(port, peer):
    row = (c.c_uint32 * 5)(5, ADDR, socket.htons(port), ADDR, socket.htons(peer))
    enabled = c.c_ubyte()

    def read():
        data = Data()
        check(api.GetPerTcpConnectionEStats(row, DATA, c.byref(enabled), 0, 1,
                                           None, 0, 0, c.byref(data), 0, c.sizeof(data)))
        return data.sent, data.received

    def toggle(value):
        check(api.SetPerTcpConnectionEStats(row, DATA, c.byref(c.c_ubyte(value)), 0, 1, 0))

    read()
    owned = not enabled.value
    if owned:
        toggle(1)
    try:
        read()
        if not enabled.value:
            raise RuntimeError('TCP EStats disabled')
        yield read
    finally:
        if owned:
            toggle(0)


def verify():
    with socket.socket() as listener, socket.socket() as client:
        listener.bind((HOST, 0))
        listener.listen()
        client.connect(listener.getsockname())
        with listener.accept()[0] as server, measure(listener.getsockname()[1], client.getsockname()[1]) as read:
            start = read()
            for src, dst, size in [(server, client, 32768), (client, server, 4096)]:
                src.sendall(bytes(size))
                dst.recv(size, socket.MSG_WAITALL)
            time.sleep(.2)
            result = tuple(b-a for a, b in zip(start, read()))
            if result != (32768, 4096):
                raise RuntimeError(f'Loopback check failed: {result}')
            print('Verified server TX/RX bytes:', result)


def sample(args):
    proc = psutil.Process(args.pid)
    connections = getattr(proc, 'net_connections', None) or proc.connections
    peers = [x.raddr.port for x in connections('tcp4')
             if x.status == 'ESTABLISHED' and x.laddr == (HOST, args.port) and x.raddr.ip == HOST
             and (not args.peer or args.peer == x.raddr.port)]
    if len(peers) != 1:
        raise RuntimeError(f'Need one active game connection, found {peers}; specify --peer if needed')
    rates = [[], []]
    with measure(args.port, peers[0]) as read, open(args.csv, 'x', newline='') as out:
        writer = csv.writer(out)
        writer.writerow(['end_utc', 'seconds', 'server_tx_bytes', 'server_rx_bytes', 'tx_mbps', 'rx_mbps'])
        first = prev = read()
        start = last = time.monotonic()
        for tick in range(1, args.seconds+1):
            time.sleep(max(0, start+tick-time.monotonic()))
            current = read()
            now = time.monotonic()
            delta = [b-a for a, b in zip(prev, current)]
            if min(delta) < 0:
                raise RuntimeError('Counter reset')
            speeds = [n*8e-6/(now-last) for n in delta]
            writer.writerow([datetime.now(timezone.utc).isoformat(), now-last, *delta, *speeds])
            out.flush()
            for series, speed in zip(rates, speeds):
                series.append(speed)
            prev, last = current, now
    for label, a, b, series in zip(['server TX', 'server RX'], first, prev, rates):
        p95 = sorted(series)[math.ceil(.95*len(series))-1]
        print(f'{label}: {b-a} bytes, Mbps avg={(b-a)*8e-6/(last-start):.4f} p95={p95:.4f} peak={max(series):.4f}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--pid', type=int, help='server PID')
    parser.add_argument('--port', type=int, default=25565)
    parser.add_argument('--peer', type=int, help='client source port')
    parser.add_argument('--seconds', type=int, default=90)
    parser.add_argument('--csv', default='bandwidth.csv')
    parser.add_argument('--self-test', action='store_true')
    args = parser.parse_args()
    if args.self_test:
        verify()
    elif args.pid and args.seconds > 0:
        sample(args)
    else:
        parser.error('Specify --self-test or --pid with positive duration')
