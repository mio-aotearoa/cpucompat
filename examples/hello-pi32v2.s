.section .text
.globl _start
_start:
    r0 = 4
    r1 = 1
    r2 = msg
    r3 = 18
    syscall
    r0 = 1
    r1 = 0
    syscall
msg:
    .ascii "Hello from pi32v2\n"
