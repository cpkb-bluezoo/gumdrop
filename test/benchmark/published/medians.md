### HTTP/1.1

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 135,028 | 1.25 | 5.64 | 13.9 | 3/3 | 8 selector loops |
| Netty 4.1 | 132,957 | 1.31 | 5.77 | 14.6 | 3/3 | 8 event loops |
| Jetty 12 | 111,354 | 1.70 | 3.60 | 14.6 | 3/3 | up to 200 pool threads |
| Node.js node:http | 113,639 | 1.64 | 4.06 | 18.8 | 3/3 | 4 processes |
| Spring Boot (Tomcat) | 60,391 | 2.62 | 15.99 | 47.5 | 3/3 | up to 200 request threads |
| FastAPI (uvicorn) | 26,285 | 6.95 | 15.47 | 117.8 | 3/3 | 4 processes |
| Laravel (FrankenPHP) | 6,000 | 32.51 | 46.14 | 596.2 | 3/3 | 8 PHP workers |

### HTTP/2

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 994,976 | 0.16 | 0.80 | 3.0 | 3/3 | 8 selector loops |
| Netty 4.1 | 538,264 | 0.26 | 2.10 | 6.3 | 3/3 | 8 event loops |
| Jetty 12 | 155,632 | 0.28 | 8.91 | 13.6 | 3/3 | up to 200 pool threads |
| Node.js node:http2 | 160,998 | 0.85 | 12.06 | 22.6 | 3/3 | 4 processes |
| Spring Boot (Tomcat) | 57,666 | 1.83 | 17.83 | 50.5 | 3/3 | up to 200 request threads |
| FastAPI (uvicorn zttp, experimental) | 25,686 | 7.08 | 19.92 | 122.3 | 3/3 | 4 processes |
| Laravel (FrankenPHP) | 5,438 | 35.65 | 50.33 | 652.9 | 3/3 | 8 PHP workers |

### HTTP/3

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 193,100 | 0.95 | 2.72 | 9.0 | 3/3 | 4 selector loops |
| Netty 4.1 (quiche) | 135,230 | 1.26 | 4.36 | 16.7 | 3/3 | 4 event loops |
| Jetty 12 (quiche) | 27,936 | 6.84 | 18.22 | 83.0 | 3/3 | up to 200 pool threads |
| Laravel (FrankenPHP, Caddy) | 5,902 | 33.59 | 51.97 | 615.2 | 3/3 | 8 PHP workers |
