.global _start
.text
_start:
    mov $4, %eax
    mov $1, %ebx
    mov $message, %ecx
    mov $18, %edx
    int $0x80
    mov $1, %eax
    xor %ebx, %ebx
    int $0x80
.section .rodata
message:
    .ascii "Hello from x86-32\n"
