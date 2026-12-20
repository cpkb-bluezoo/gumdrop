### HTTP/1.1

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 149,054 | 0.87 | 6.42 | 14.3 | 3/3 | 8 selector loops |
| Netty 4.1 | 153,687 | 1.11 | 4.85 | 13.9 | 3/3 | 8 event loops |
| Jetty 12 | 127,999 | 1.44 | 2.82 | 14.1 | 3/3 | up to 200 pool threads |
| Node.js node:http | 127,941 | 1.44 | 3.54 | 18.9 | 3/3 | 4 processes |
| Spring Boot (Tomcat) | 43,986 | 2.88 | 19.92 | 75.1 | 3/3 | up to 200 request threads |
| FastAPI (uvicorn) | 26,861 | 6.95 | 13.89 | 125.6 | 3/3 | 4 processes |
| Laravel (FrankenPHP) | 4,535 | 44.04 | 55.58 | 825.6 | 3/3 | 8 PHP workers |

### HTTP/2

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 784,067 | 0.20 | 1.02 | 4.4 | 3/3 | 8 selector loops |
| Netty 4.1 | 472,053 | 0.29 | 2.42 | 7.6 | 3/3 | 8 event loops |
| Jetty 12 | 195,162 | 0.38 | 5.90 | 12.2 | 3/3 | up to 200 pool threads |
| Node.js node:http2 | 152,322 | 0.97 | 11.01 | 24.6 | 3/3 | 4 processes |
| Spring Boot (Tomcat) | 58,348 | 1.61 | 18.87 | 54.8 | 3/3 | up to 200 request threads |
| FastAPI (uvicorn zttp, experimental) | 26,270 | 7.08 | 17.30 | 127.5 | 3/3 | 4 processes |
| Laravel (FrankenPHP) | 4,385 | 45.09 | 57.67 | 841.1 | 3/3 | 8 PHP workers |

### HTTP/3

| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |
|---|---:|---:|---:|---:|---:|---|
| Gumdrop | 206,284 | 0.90 | 2.52 | 9.6 | 3/3 | 4 selector loops |
| Netty 4.1 (quiche) | 144,060 | 1.19 | 4.09 | 16.6 | 3/3 | 4 event loops |
| Jetty 12 (quiche) | 17,754 | 11.27 | 15.12 | 137.6 | 3/3 | up to 200 pool threads |
| Laravel (FrankenPHP, Caddy) | 4,494 | 44.31 | 58.63 | 822.5 | 3/3 | 8 PHP workers |
