/* TAWC's app as remote binds see it (include/remote.h): answers on the
 * abstract socket from a thread of the test, out of the bind's source. */
#pragma once

#include <stdbool.h>

#include "remote.h"

#define RA_LOG 256

struct remote_app {
	int  delay_ms;             /* before every answer */
	bool never;                /* no answers at all */
	int  lease_ms;             /* what PREPARE vouches for */
	int  fills;                /* OPEN brings a file called "hollow" its
				    * contents once it is asked this often more */
	int  asked[32];            /* requests, by op */
	struct tawc_remote_req last;  /* the last one that is no PREPARE */
	char p1[512], p2[512];
	/* inside */
	int  sock;
	char src[512];
};

/* `src`: the bind's source. One at a time per uid. */
bool remote_app_start(struct remote_app *a, const char *src);
void remote_app_stop(struct remote_app *a);
