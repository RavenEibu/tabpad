CC ?= gcc
CFLAGS ?= -O2 -Wall -Wextra
LIBS ?= -lsystemd -lpthread

all: tabpad-server

tabpad-server: tabpad-server.c
	$(CC) $(CFLAGS) -o $@ $< $(LIBS)

clean:
	rm -f tabpad-server
