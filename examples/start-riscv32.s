.global _start
.text
_start:
    mv a0, sp
    call start_c
    li a7, 93
    ecall
