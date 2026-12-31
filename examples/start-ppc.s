.global _start
.text
_start:
    lwz 3, 0(1)
    addi 4, 1, 4
    bl main
    li 0, 1
    sc
