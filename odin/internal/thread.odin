// What the packages here share and no one else needs.
package internal

import "base:runtime"
import "core:mem"
import "core:thread"

// Starts a thread that runs `fn` with context `ctx`, but for the temporary allocator, which is the thread's own and is
// freed when it ends. Nil if none could be started; join and free it with `thread.destroy`.
start_thread :: proc(data: ^$T, $fn: proc(data: ^T), ctx: runtime.Context, allocator: mem.Allocator) -> ^thread.Thread {
	context.allocator = allocator
	return thread.create_and_start_with_poly_data(
		data,
		proc(data: ^T) {
			temp := &runtime.global_default_temp_allocator_data
			context.temp_allocator = runtime.default_temp_allocator(temp)
			// `core:thread` leaves this to threads that are given a context.
			defer runtime.default_temp_allocator_destroy(temp)
			fn(data)
		},
		init_context = ctx,
	)
}
