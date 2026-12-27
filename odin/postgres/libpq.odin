#+private
package postgres

import "core:c"

when ODIN_OS == .Windows {
	foreign import pq "system:libpq.lib"
} else {
	foreign import pq "system:pq"
}

PGconn :: struct {}
PGresult :: struct {}

CONNECTION_OK :: 0
PGRES_COMMAND_OK :: 1
PGRES_TUPLES_OK :: 2
SQLSTATE :: c.int('C')
UNIQUE_VIOLATION :: "23505"

@(default_calling_convention = "c")
foreign pq {
	PQconnectdb :: proc(conninfo: cstring) -> ^PGconn ---
	PQstatus :: proc(conn: ^PGconn) -> c.int ---
	PQerrorMessage :: proc(conn: ^PGconn) -> cstring ---
	PQfinish :: proc(conn: ^PGconn) ---
	PQsetNoticeProcessor :: proc(conn: ^PGconn, processor: proc "c" (arg: rawptr, message: cstring), arg: rawptr) -> rawptr ---
	PQexecParams :: proc(conn: ^PGconn, command: cstring, nParams: c.int, paramTypes: rawptr, paramValues: [^]rawptr, paramLengths: [^]c.int, paramFormats: [^]c.int, resultFormat: c.int) -> ^PGresult ---
	PQresultStatus :: proc(res: ^PGresult) -> c.int ---
	PQresultErrorField :: proc(res: ^PGresult, field: c.int) -> cstring ---
	PQresultErrorMessage :: proc(res: ^PGresult) -> cstring ---
	PQntuples :: proc(res: ^PGresult) -> c.int ---
	PQnfields :: proc(res: ^PGresult) -> c.int ---
	PQgetisnull :: proc(res: ^PGresult, row, column: c.int) -> c.int ---
	PQgetvalue :: proc(res: ^PGresult, row, column: c.int) -> [^]byte ---
	PQgetlength :: proc(res: ^PGresult, row, column: c.int) -> c.int ---
	PQcmdTuples :: proc(res: ^PGresult) -> cstring ---
	PQclear :: proc(res: ^PGresult) ---
}
