CC ?= gcc
CFLAGS ?= -O2 -Wall -Wextra

all: tabpad-server

tabpad-server: tabpad-server.c
	$(CC) $(CFLAGS) -o $@ $<

clean:
	rm -f tabpad-server
