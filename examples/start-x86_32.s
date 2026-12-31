.global _start
.text
_start:
    mov (%esp), %eax
    lea 4(%esp), %ecx
    and $-16, %esp
    sub $8, %esp
    push %ecx
    push %eax
    call main
    mov %eax, %ebx
    mov $1, %eax
    int $0x80
