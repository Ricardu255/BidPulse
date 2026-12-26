"""Exercise the packaged relay across two JVMs. Disposable CI services only."""
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
import uuid


def main():
    env = os.environ
    db = re.fullmatch(r"jdbc:mysql://127\.0\.0\.1:(\d+)/(\w+_it)(?:\?.*)?", env["BIDPULSE_JDBC_URL"])
    if not (env.get("BIDPULSE_IT") == "true" and db
            and env["BIDPULSE_REDIS_HOST"] == "127.0.0.1"
            and env["BIDPULSE_REDIS_DATABASE"] == "1"
            and re.fullmatch(r"127\.0\.0\.1:\d+", env["BIDPULSE_KAFKA_BOOTSTRAP"])
            and all(env[key].startswith("bidpulse_it_") for key in
                    ("BIDPULSE_KAFKA_TOPIC", "BIDPULSE_KAFKA_DLT_TOPIC"))):
        raise RuntimeError("Requires isolated loopback integration services")

    jar, = Path("target").glob("bidpulse-engine-*.jar")
    client = ["mysql", "--no-defaults", "--protocol=TCP", "-h127.0.0.1", "-P", db[1],
              "-u", env["BIDPULSE_DB_USERNAME"], "-BN", db[2]]

    def sql(statement):
        return subprocess.check_output(client, input=statement, text=True, timeout=10,
                                       env=dict(env, MYSQL_PWD=env["BIDPULSE_DB_PASSWORD"])).strip()

    ad = 100000000 + secrets.randbelow(900000000)
    first, second = str(uuid.uuid4()), str(uuid.uuid4())
    trigger = "hold_" + uuid.uuid4().hex

    def enqueue(event):
        payload = json.dumps(dict(eventId=event, requestId=event, ts=int(time.time()*1000),
                                  adId=ad, advertiserId=1, winBid=1, payPrice=0.02,
                                  priceMode=1, hasAd=True, fallback=False))
        sql(f"INSERT INTO bid_event_outbox(event_id,part_key,payload) VALUES ('{event}','{ad}','{payload}')")

    def run_until(event, pending):
        # Same partition key for both events. Processing the second gives us a
        # barrier after replaying the first in each consumer group.
        query = f"""SELECT
            (SELECT COUNT(*) FROM processed_event WHERE event_id='{event}'
             AND grp IN ('billing-recon','freq-antifraud','hourly-preagg')),
            (SELECT COUNT(*) FROM bid_event_outbox WHERE event_id IN ('{first}','{second}'))"""
        with subprocess.Popen(["java", "-jar", str(jar), "--server.port=0"],
                              stdout=subprocess.DEVNULL) as app:
            try:
                deadline = time.monotonic() + 100
                while time.monotonic() < deadline and app.poll() is None:
                    if sql(query) == f"3\t{pending}":
                        print(f"JVM {app.pid}: all consumers committed, pending={pending}", flush=True)
                        return
                    time.sleep(.5)
                raise RuntimeError(f"Relay did not reach checkpoint. Exit={app.poll()}, counts={sql(query)}")
            finally:
                if app.poll() is None:
                    app.kill()
                app.wait(timeout=15)

    # A delete is only attempted after broker ACK. Hold this event in MySQL
    # until the first JVM has exited, even if the scheduler tries again.
    sql(f"""DELIMITER //
CREATE TRIGGER {trigger} BEFORE DELETE ON bid_event_outbox FOR EACH ROW
BEGIN
    IF OLD.event_id='{first}' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='hold for restart'; END IF;
END//
DELIMITER ;
""")
    try:
        enqueue(first)
        run_until(first, 1)
    finally:
        sql(f"DROP TRIGGER {trigger}")

    # The second event is durable but has never been sent.
    enqueue(second)
    run_until(second, 0)
    counts = sql(f"""SELECT
        (SELECT COUNT(*) FROM billing_event WHERE event_id IN ('{first}','{second}') AND pay_price=0.02),
        (SELECT SUM(impressions) FROM bid_stat_hourly WHERE ad_id={ad}),
        (SELECT SUM(spend)=0.04 FROM bid_stat_hourly WHERE ad_id={ad}),
        (SELECT cnt FROM ad_freq WHERE ad_id={ad})""")
    if counts != "2\t2\t1\t2":
        raise AssertionError(f"Expected two bills, two impressions, 0.04 spend and frequency two. Got {counts}")
    print("Outbox drained, both events applied once per group.")


if __name__ == "__main__":
    main()
