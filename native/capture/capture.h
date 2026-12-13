#ifndef REVERB_CAPTURE_H
#define REVERB_CAPTURE_H
#include <stdint.h>

/* One owner per epoch. The caller serializes ALL access (including close) and
 * never reuses a handle after close. Epoch is a positive generation, not an
 * address validator. Do not expose these pointers to an untrusted caller. */
typedef struct Capture Capture;
Capture *capture_open(int64_t epoch, int32_t frame_bytes, int32_t max_read_bytes,
                      int32_t ring_bytes, int32_t packet_slots);
/* Returns 1 and fills reply; 0 for null arguments or wrong epoch, no output.
 * reply[0]: 1 success/true, 0 denied/false, -1 protocol error, -2 stalled
 * input (caller must still ACK with zero). Non-boolean results noted below.
 * reply[1..2]: extras below; reply[3..12]: terminal (0 open, 1 exhausted,
 * 2 stop, 3 teardown, 4 writer failure, 5 input failure), occupied bytes,
 * high water bytes, occupied packets, high water packets, reading, has fence,
 * can schedule read, drained, has queued packets. Use a disjoint output array. */
int32_t capture_apply(Capture *, int64_t epoch, int32_t op, int64_t a, int64_t b, int64_t reply[13]);
/* 1 consumes the handle. 0 keeps ownership (wrong epoch or not drained). */
int32_t capture_close(Capture *, int64_t epoch);
enum CaptureOp {
    STATUS=0, RESERVE=1, /* requested, frame bytes -> sequence, accepted bytes, logical start */
    ACK=2, /* sequence, actual bytes -> kept, stage in writer scratch, ring offset */
    POLL=3, /* through sequence -> sequence, byte count, logical start */
    TRANSFER=4, DONE=5, /* packet sequence, DONE b != 0 counts delivered frames */
    FENCE=6, /* flags (pause 1, wait 2, deferred 4) -> id, after sequence */
    OPTIONAL=7, STOP_FENCE=8, /* stop: only if reading -> id, after sequence */
    PREFIX=9, PREPARE=10, MAY_EXECUTE=11, RELEASE_PAUSE=12, FINISH=13, /* fence id */
    UNBLOCKS=14, /* stop id, blocked id */
    AFTER=15, /* fence id -> current after sequence */
    BEGIN_RELEASE=16, END_RELEASE=17, STOP=18, /* preserve in-flight */
    INPUT_FAILED=19, WRITER_FAILED=20,
    TAKE=21, /* POLL and TRANSFER together, same arguments/result as POLL */
    KICK_READ=22, /* pending controls -> posted */
    /* A scheduled RESERVE consumes its pending post, including on refusal. */
    RETRY_READ=24, /* denied=0, otherwise delay (ms) + 1 */
    REVOKE=25, RETIRE=26, /* forced release; retire with a != 0 for matching input */
    CLAIM_FAILURE=27, READ_POSTED=28, PROCESSED_FRAMES=29,
    SETTLE_FENCE=30, /* id, require prefix -> 0 blocked, 1 open, 2 terminal; reply[1] final boundary */
    TAKE_FENCED=31, /* fence id -> TAKE through its current prefix */
    SETTLE_PACKET=32, /* sequence, flags: delivered 1, control 2, failure 4 -> 1 idle, 2 wake writer */
    COMMAND_FENCE=33 /* mode 2,3,7 normal; 8 optional; 9 exact Stop; 10 conditional Stop. reply[2] waits for read. */
};
#endif
