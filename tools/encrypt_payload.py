#!/usr/bin/env python3
"""
Encrypt native binaries for in-memory payload deployment.
Uses XOR with the Phantom C2 key for consistency.

Usage:
    python encrypt_payload.py <input.elf> [output.bin]
    python encrypt_payload.py --decrypt <input.bin> [output.elf]

If output path is omitted, writes to <input>.enc / <input>.dec
"""

import sys
import os

XOR_KEY = bytes([0xC5, 0xD8, 0xAB, 0x0E, 0xE3, 0xDC, 0x47, 0x2E, 0x7B, 0xCA, 0xAD, 0x6C, 0x11, 0x3D, 0x71, 0xE8])


def xor_transform(data: bytes) -> bytes:
    return bytes(b ^ XOR_KEY[i % len(XOR_KEY)] for i, b in enumerate(data))


def encrypt(input_path: str, output_path: str | None = None):
    if output_path is None:
        output_path = input_path + ".enc"
    with open(input_path, "rb") as f:
        plain = f.read()
    encrypted = xor_transform(plain)
    with open(output_path, "wb") as f:
        f.write(encrypted)
    print(f"[+] Encrypted {len(plain)} bytes -> {output_path}")
    return output_path


def decrypt(input_path: str, output_path: str | None = None):
    if output_path is None:
        base, _ = os.path.splitext(input_path)
        output_path = base + ".dec"
    with open(input_path, "rb") as f:
        encrypted = f.read()
    plain = xor_transform(encrypted)
    with open(output_path, "wb") as f:
        f.write(plain)
    os.chmod(output_path, 0o755)
    print(f"[+] Decrypted {len(plain)} bytes -> {output_path}")
    return output_path


def embed_c_array(input_path: str, var_name: str = "payload") -> str:
    with open(input_path, "rb") as f:
        data = f.read()
    hex_bytes = ", ".join(f"0x{b:02x}" for b in data)
    return f"static const unsigned char {var_name}[] = {{\n    {hex_bytes}\n}};\nstatic const unsigned int {var_name}_len = {len(data)};\n"


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)

    if sys.argv[1] == "--decrypt":
        if len(sys.argv) < 2:
            print("Usage: encrypt_payload.py --decrypt <input.bin> [output.elf]")
            sys.exit(1)
        decrypt(sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)
    elif sys.argv[1] == "--embed":
        if len(sys.argv) < 3:
            print("Usage: encrypt_payload.py --embed <input.enc> [var_name]")
            sys.exit(1)
        var = sys.argv[3] if len(sys.argv) > 3 else "payload"
        print(embed_c_array(sys.argv[2], var))
    else:
        encrypt(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
