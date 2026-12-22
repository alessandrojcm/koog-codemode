import Config

# `durable: false` leaves only `Codemode.run/3`, which needs no database.
config :codemode,
  durable: true,
  postgres: [
    hostname: "127.0.0.1",
    port: 55_433,
    username: "codemode",
    password: "codemode",
    database: "codemode",
    pool_size: 5
  ]
