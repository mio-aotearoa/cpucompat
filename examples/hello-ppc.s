.global _start
.text
_start:
    li 0, 4
    li 3, 1
    lis 4, message@ha
    addi 4, 4, message@l
    li 5, 15
    sc
    li 0, 1
    li 3, 0
    sc
.data
message:
    .ascii "Hello from PPC\n"
