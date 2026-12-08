// L3 静态入口桥：x0=ArtMethod*, x1..x7 参数, d0..d7 浮点；保存后交给 C 分发，
// 再恢复寄存器并尾跳到 backup。运行期不生成代码，满足 16 KiB + 无 RWX。
    .text
    .global art_shim_entry
    .type art_shim_entry, %function
art_shim_entry:
    stp x29, x30, [sp, #-16]!
    sub sp, sp, #144
    stp x0, x1, [sp, #0]
    stp x2, x3, [sp, #16]
    stp x4, x5, [sp, #32]
    stp x6, x7, [sp, #48]
    stp d0, d1, [sp, #64]
    stp d2, d3, [sp, #80]
    stp d4, d5, [sp, #96]
    stp d6, d7, [sp, #112]
    mov x0, sp
    bl  art_dispatch
    mov x9, x0
    ldp d0, d1, [sp, #64]
    ldp d2, d3, [sp, #80]
    ldp d4, d5, [sp, #96]
    ldp d6, d7, [sp, #112]
    ldp x0, x1, [sp, #0]
    ldp x2, x3, [sp, #16]
    ldp x4, x5, [sp, #32]
    ldp x6, x7, [sp, #48]
    add sp, sp, #144
    ldp x29, x30, [sp], #16
    br  x9
    .size art_shim_entry, .-art_shim_entry
