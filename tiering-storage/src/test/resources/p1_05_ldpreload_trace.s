	.section .rodata
log_path: .asciz "/tmp/tkv-fsync-probe.log"
env_log_name: .asciz "TKV_FSYNC_LOG"
nl: .byte 10
op_fsync: .ascii " F"
op_fdatasync: .ascii " D"
fmt_fd: .asciz "/proc/self/fd/%d"
name_fsync: .asciz "fsync"
name_fdatasync: .asciz "fdatasync"

	.text
	.globl fsync
	.type fsync,@function
fsync:
	pushq %rbp
	movq %rsp, %rbp
	pushq %r12
	pushq %r13
	movl %edi, %r12d
	leaq op_fsync(%rip), %rsi
	call log_fd
	movq $-1, %rdi
	leaq name_fsync(%rip), %rsi
	call dlsym@PLT
	movl %r12d, %edi
	call *%rax
	popq %r13
	popq %r12
	popq %rbp
	ret
	.size fsync, .-fsync

	.globl fdatasync
	.type fdatasync,@function
fdatasync:
	pushq %rbp
	movq %rsp, %rbp
	pushq %r12
	pushq %r13
	movl %edi, %r12d
	leaq op_fdatasync(%rip), %rsi
	call log_fd
	movq $-1, %rdi
	leaq name_fdatasync(%rip), %rsi
	call dlsym@PLT
	movl %r12d, %edi
	call *%rax
	popq %r13
	popq %r12
	popq %rbp
	ret
	.size fdatasync, .-fdatasync

	.type log_fd,@function
log_fd:
	pushq %rbp
	movq %rsp, %rbp
	pushq %rbx
	pushq %r12
	pushq %r13
	pushq %r14
	pushq %r15
	subq $392, %rsp
	movl %edi, %r12d
	movq %rsi, %r13
	leaq env_log_name(%rip), %rdi
	call getenv@PLT
	testq %rax, %rax
	jz .Ldefault_log
	movq %rax, %rbx
	jmp .Lhave_log
.Ldefault_log:
	leaq log_path(%rip), %rbx
.Lhave_log:
	movl $257, %eax
	movl $-100, %edi
	movq %rbx, %rsi
	movl $0x441, %edx
	movl $420, %r10d
	syscall
	testl %eax, %eax
	js .Ldone
	movl %eax, %r14d
	leaq (%rsp), %rdi
	movl $64, %esi
	leaq fmt_fd(%rip), %rdx
	movl %r12d, %ecx
	xorl %eax, %eax
	call snprintf@PLT
	leaq (%rsp), %rdi
	leaq 64(%rsp), %rsi
	movl $255, %edx
	call readlink@PLT
	movq %rax, %r15
	testq %rax, %rax
	js .Lafterpath
	movl $1, %eax
	movl %r14d, %edi
	leaq 64(%rsp), %rsi
	movq %r15, %rdx
	syscall
	movl $1, %eax
	movl %r14d, %edi
	movq %r13, %rsi
	movl $2, %edx
	syscall
	movl $1, %eax
	movl %r14d, %edi
	leaq nl(%rip), %rsi
	movl $1, %edx
	syscall
.Lafterpath:
	movl $3, %eax
	movl %r14d, %edi
	syscall
.Ldone:
	addq $392, %rsp
	popq %r15
	popq %r14
	popq %r13
	popq %r12
	popq %rbx
	popq %rbp
	ret
	.size log_fd, .-log_fd
	.section .note.GNU-stack,"",@progbits
