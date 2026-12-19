#!/usr/bin/env python3

import argparse
import os
import shlex
import subprocess
import sys
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path

from ptrace.debugger import ProcessError, PtraceDebugger, PtraceProcess

debugger = PtraceDebugger()

DEBUG_SESSION_FILE = Path("/tmp/game-cheat-session.txt")

IS_ONGOING_SESSION = DEBUG_SESSION_FILE.exists()


@dataclass(frozen=True, slots=True)
class MemoryRegion:
    start: int
    end: int
    permissions: str
    offset: int
    pathname: str

    @property
    def size(self) -> int:
        return self.end - self.start

    @property
    def readable(self) -> bool:
        return self.permissions[0] == "r"

    @property
    def writable(self) -> bool:
        return self.permissions[1] == "w"

    @property
    def executable(self) -> bool:
        return self.permissions[2] == "x"


class ProcMaps:
    def __init__(self, pid: int):
        self.path = Path(f"/proc/{pid}/maps")

    def regions(self) -> Iterator[MemoryRegion]:
        with self.path.open() as maps:
            for line in maps:
                yield self.parse_region(line)

    @staticmethod
    def parse_region(line: str) -> MemoryRegion:
        fields = line.split(maxsplit=5)
        start, end = fields[0].split("-")

        return MemoryRegion(
            start=int(start, 16),
            end=int(end, 16),
            permissions=fields[1],
            offset=int(fields[2], 16),
            pathname=fields[5].strip() if len(fields) > 5 else "",
        )


class DebugSession:
    def __init__(self, pid, process: PtraceProcess) -> None:
        self.pid = pid
        self.process = process
        self.maps = ProcMaps(self.pid)
        self.found_regions: list[MemoryRegion] = []

    def _readable_regions(self):
        return (region for region in self.maps.regions() if region.readable)

    def _writable_regions(self):
        return (region for region in self.maps.regions() if region.writable)

    def _rw_regions(self):
        return (
            region
            for region in self.maps.regions()
            if region.writable and region.readable
        )

    def continue_process(self):
        self.process.cont()

    def clear_results(self):
        self.found_regions.clear()

    def read_bytes(self, address: int, byte_count: int) -> bytes:
        read_bytes = self.process.readBytes(address, byte_count)

        if not isinstance(read_bytes, bytes):
            raise TypeError

        return read_bytes

    def find_integer(self, value: int, size: int, signed: bool):
        bytes_to_find = value.to_bytes(size, sys.byteorder, signed=signed)

        for reg in self._rw_regions():
            slices = reg.size // size

            for _ in range(slices):
                offset = _

                try:
                    present_bytes = self.read_bytes(reg.start + offset, size)
                except ProcessError as error:
                    print(f"Region: {hex(reg.start)}-{hex(reg.end)}")
                    print(f"Permissions: {reg.permissions}")
                    print(f"Ptath: {reg.pathname}")
                    print(f"Address: {hex(reg.start + offset)}")
                    print(error)
                    continue

                if present_bytes == bytes_to_find:
                    self.found_regions.append(reg)

        matches = len(self.found_regions)
        if matches != 0:
            print(f"Found {matches} possible matches")
        return self.found_regions

    def find_uint8(self, value: int):
        return self.find_integer(value, size=1, signed=False)

    def find_uint16(self, value: int):
        return self.find_integer(value, size=2, signed=False)

    def find_uint32(self, value: int):
        return self.find_integer(value, size=4, signed=False)

    def find_uint64(self, value: int):
        return self.find_integer(value, size=8, signed=False)

    def find_int8(self, value: int):
        return self.find_integer(value, size=1, signed=True)

    def find_int16(self, value: int):
        return self.find_integer(value, size=2, signed=True)

    def find_int32(self, value: int):
        return self.find_integer(value, size=4, signed=True)

    def find_int64(self, value: int):
        return self.find_integer(value, size=8, signed=True)

    def print_regions(self):

        for region in self.maps.regions():
            print(hex(region.start), region.size, region.pathname)


def find_pids_by_name(program_name: str) -> list[int]:
    result = subprocess.run(
        ["pgrep", "--", program_name], capture_output=True, text=True, check=False
    )

    if result.returncode != 0:
        return []

    return [int(pid) for pid in result.stdout.splitlines()]


def debug_pid(pid: int) -> PtraceProcess:
    process = debugger.addProcess(pid, False)

    if not IS_ONGOING_SESSION:
        DEBUG_SESSION_FILE.touch()
        print("New Session")

    return process


def close_session() -> None:
    if IS_ONGOING_SESSION:
        os.remove(DEBUG_SESSION_FILE)
        print("Session Closed")


def main():
    debug_session: DebugSession | None = None
    latest_pid = -1
    parser = argparse.ArgumentParser(
        description="GameCheater Daemon", exit_on_error=False
    )

    commands = parser.add_subparsers(dest="commands", required=True)

    # FIND
    find_parser = commands.add_parser("find-pid", help="Find a process by name")
    find_parser.add_argument("name", help="Process name")

    # DEBUG
    debug = commands.add_parser("debug-pid", help="Attach a process by pid")
    debug.add_argument("pid", help="Process pid")

    # DEBUG LATEST
    commands.add_parser("debug-latest", help="Attach a process by latest found pid")

    # CONTINUE
    commands.add_parser("continue", help="Continue process")

    # READ BYTES
    read_bytes_command = commands.add_parser("rb", help="Read bytes")
    read_bytes_command.add_argument("address", help="Memory location")
    read_bytes_command.add_argument("bytes", help="Bytes count")

    # WRITE BYTES
    write_bytes_command = commands.add_parser("wb", help="Write bytes")
    write_bytes_command.add_argument("address", help="Memory location")
    write_bytes_command.add_argument("bytes", help="Actual bytes")

    # LIST REGIONS
    commands.add_parser("ls-regions", help="List process memory regions")

    # FIND INTEGER
    find_ints_command = commands.add_parser("find-int", help="Find integer")

    find_ints_command.add_argument("--value", type=int, required=True)

    find_ints_command.add_argument(
        "--size",
        type=int,
        choices=[8, 16, 32, 64],
        default=32,
    )

    find_ints_command.add_argument(
        "--signed",
        action=argparse.BooleanOptionalAction,
        default=False,
    )

    # CLOSE SESSION
    commands.add_parser("close-session", help="Close ongoing debug session")

    def get_active_session() -> DebugSession:
        if not debug_session:
            print("No Active Session")
            raise ValueError
        return debug_session

    while True:
        prompt = input(">_ ")
        tokens = shlex.split(prompt)

        if not tokens:
            continue

        if tokens == "exit" or tokens == "quit":
            break

        args = parser.parse_args(tokens)

        match args.commands:
            case "ls-regions":
                get_active_session().print_regions()

            case "debug-pid":
                pid = args.pid

                if not pid:
                    print(f"Invalid value: {pid}")
                    continue

                process = debug_pid(pid)
                debug_session = DebugSession(pid, process)

            case "debug-latest":
                if latest_pid == -1:
                    print(f"Invalid value: {latest_pid}")
                    continue

                process = debug_pid(latest_pid)
                debug_session = DebugSession(latest_pid, process)

            case "close-session":
                close_session()
                break
            case "continue":
                get_active_session().continue_process()

            case "rb":
                address = args.address
                byte_count = args.bytes

                print(get_active_session().read_bytes(address, int(byte_count)))

            case "find-int":
                regions = []
                size = args.size
                signed = args.signed
                value = args.value

                match size, signed:
                    case 8, False:
                        regions = get_active_session().find_uint8(value)
                    case 16, False:
                        regions = get_active_session().find_uint16(value)
                    case 32, False:
                        regions = get_active_session().find_uint32(value)
                    case 64, False:
                        regions = get_active_session().find_uint64(value)

                print(regions)

            case "find-pid":
                pids = find_pids_by_name(args.name)

                if len(pids) == 0:
                    print("Nothing")
                    continue

                latest_pid = pids[0]

                print(pids)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    finally:
        close_session()
