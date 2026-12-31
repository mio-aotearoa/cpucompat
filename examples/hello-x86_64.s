# Build with: gcc -nostdlib -static -o hello-x86_64 hello-x86_64.s
.global _start
.text
_start:
    mov $1, %rax          # write
    mov $1, %rdi          # stdout
    lea message(%rip), %rsi
    mov $length, %rdx
    syscall
    mov $60, %rax         # exit
    xor %rdi, %rdi
    syscall

.section .rodata
message:
    .ascii "Hello from x86-64\n"
    .equ length, . - message
