.global _start
.text
_start:
    mov r0, #1
    ldr r1, =message
    mov r2, #17
    mov r7, #4
    svc #0
    mov r0, #0
    mov r7, #1
    svc #0
.data
message:
    .ascii "Hello from ARMv7\n"
