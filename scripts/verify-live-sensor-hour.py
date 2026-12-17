#!/usr/bin/env python3
"""Compare a dedicated PG19 test participant's Parquet download with files/hour and files/hour-live."""
import csv
import hashlib
import re
import struct
import sys
from datetime import datetime
from pathlib import Path
from uuid import UUID

import pyarrow as pa
import pyarrow.parquet as pq


def require(ok, message):
    if not ok:
        raise ValueError(message)


def tsv(path):
    with path.open(encoding="utf-8", newline="") as source:
        yield from csv.DictReader(source, delimiter="\t")


def instant(text):
    # Keep all nine digits through addition of the monotonic offsets. PG19 truncates the final instant.
    parsed = datetime.fromisoformat(text)
    require(parsed.utcoffset() is not None, "Missing time zone offset")
    fraction = re.search(r"\.(\d{1,9})(?:Z|[+-])", text)
    nanos = int(fraction[1].ljust(9, "0")) if fraction else 0
    return int(parsed.replace(microsecond=0).timestamp()) * 10**9 + nanos, int(parsed.utcoffset().total_seconds())


def read_oracle(root, device=None):
    hour, live = root / "hour", root / "hour-live"
    (completion,) = tsv(live / "complete.tsv")
    expected, queue_ids, last = {}, set(), {}
    first_accel = lineage = None
    previous_seq = 0
    versions = set()
    generations = {}
    records = iter(tsv(live / "records.tsv"))
    index = list(tsv(hour / "index.tsv"))
    require(len(index) == int(completion["bursts"]) > 0, "Incomplete hour")
    for i, (row, receipt) in enumerate(zip(index, tsv(live / "receipts.tsv"), strict=True), 1):
        name = f"{i:06d}.pb"
        require(row["file"] == receipt["file"] == name, "Wrong receipt or file order")
        require(hashlib.sha256((hour / name).read_bytes()).hexdigest() == receipt["sha256"], "Changed protobuf")
        source, width = {9: ("accelerometer", 3), 16: ("light", 1)}[int(row["source_id"])]
        require(int(row["value_count"]) == width and receipt["source"] == "android_sensor_" + source, "Wrong sensor")
        require(previous_seq < int(row["capture_seq"]) == int(receipt["capture_seq"]), "Wrong capture sequence")
        previous_seq = int(row["capture_seq"])
        require(int(receipt["settings_version"]) > 0 and int(receipt["decision_seq"]) > 0 and
                int(receipt["generation"]) >= 0, "Invalid authorization")
        versions.add((receipt["settings_version"], receipt["decision_seq"]))
        require(len(versions) == 1 and generations.setdefault(source, receipt["generation"]) == receipt["generation"],
                "Authorization changed during capture")
        lineage = lineage or receipt["lineage"]
        require(re.fullmatch(r"[1-9]\d*:[1-9]\d*", lineage) and lineage == receipt["lineage"] and
                re.fullmatch(r"[A-F0-9]{8}/[A-F0-9]{8}", receipt["accepted_lsn"]), "Invalid acceptance mark")
        start, _ = instant(row["utc_start"])
        lines = (hour / f"{i:06d}.tsv").read_text().splitlines()
        require(len(lines) == int(row["readings"]) == int(receipt["readings"]) > 0, "Wrong sample count")
        for position, line in enumerate(lines):
            record = next(records)
            require(record["file"] == name and int(record["position"]) == position, "Wrong position")
            raw, delta = line.rsplit("\t", 1)
            axes = raw.split("\t")
            require(len(axes) == width and all(re.fullmatch("[a-f0-9]{8}", x) for x in axes), "Invalid raw words")
            stamp, offset = instant(record["timestamp"])
            require(stamp == start + int(delta) and offset == int(receipt["offset_seconds"]) and
                    (position or int(delta) == 0) and stamp >= last.get(source, stamp), "Wrong sample time")
            if source == "accelerometer":
                require(stamp - last.get(source, stamp) < 40 * 10**9, "Accelerometer gap")
            last[source] = stamp
            if source == "accelerometer" and first_accel is None:
                first_accel = stamp
            queue_id = UUID(record["queue_id"])
            key = UUID(record["expected_sample_id"])
            if device is not None:
                require(key == exported_id(device, int(row["source_id"]), previous_seq, position),
                        "Sample ID differs from original burst position")
            require(queue_id not in queue_ids and key not in expected, "Duplicate oracle ID")
            queue_ids.add(queue_id)
            accuracy = int(record["accuracy"])
            expected[key] = (source, stamp // 1000, offset, receipt["zone"], None if accuracy == -128 else accuracy,
                             tuple(int(x, 16) for x in axes))
    require(next(records, None) is None and first_accel is not None and "light" in last, "Incomplete sensor set")
    require(last["accelerometer"] - first_accel == int(completion["elapsed_ns"]) >= 3600 * 10**9, "Short hour")
    return expected


def word(column, index):
    # Reading Python floats would change signaling NaN bits.
    require(column.type == pa.float32(), "Expected float32")
    if not column[index].is_valid:
        return None
    return struct.unpack_from("<I", column.buffers()[1], (index + column.offset) * 4)[0]


def read_export(parquet, *, include_device=False):
    samples = {}
    devices = set()
    columns = ["sample_id", "sensor_type", "sample_timestamp", "timezone", "accuracy", "values", *"xyzw"]
    if include_device:
        columns.append("random_device_id")
    with pq.ParquetFile(parquet) as data:
        for batch in data.iter_batches(batch_size=8192, columns=columns, use_threads=False):
            if include_device:
                devices.update(UUID(key) for key in batch.column("random_device_id").to_pylist())
                require(len(devices) == 1, "Expected one public device in this study")
            values = batch.column("values")
            require(pa.types.is_list(values.type) and not values.null_count, "Invalid values column")
            flat = values.flatten()
            base = 0
            for i, count in enumerate(values.value_lengths().to_pylist()):
                key = UUID(batch.column("sample_id")[i].as_py())
                require(key not in samples, "Duplicate exported sample")
                source = batch.column("sensor_type")[i].as_py()
                require({"light": 1, "accelerometer": 3}.get(source) == count, "Unexpected sensor or axis count")
                axes = tuple(word(flat, base + k) for k in range(count))
                base += count
                require(None not in axes and
                        tuple(word(batch.column(axis), i) for axis in "xyzw") == axes + (None,) * (4 - count),
                        "Scalar axis differs from values")
                stamp, offset = instant(batch.column("sample_timestamp")[i].as_py())
                samples[key] = (source, stamp // 1000, offset, batch.column("timezone")[i].as_py(),
                                batch.column("accuracy")[i].as_py(), axes)
    return samples, next(iter(devices), None)


def exported_id(device, source, sequence, position):
    # Java UUID.nameUUIDFromBytes over the same binary fields as SensorExportReading.sampleId.
    raw = device.bytes + struct.pack(">iqi", source, sequence, position)
    return UUID(bytes=hashlib.md5(raw, usedforsecurity=False).digest(), version=3)


def verify_manifest(manifest, device, samples):
    remaining = set(samples)
    for burst in tsv(manifest):
        source, sequence, count = (int(burst[key]) for key in ("source", "capture_seq", "reading_count"))
        require(source in (9, 16) and sequence > 0 and 0 < count <= len(remaining), "Invalid PG19 burst")
        for position in range(count):
            key = exported_id(device, source, sequence, position)
            require(key in remaining, "Missing or repeated PG19 burst reading")
            require(samples[key][0] == {9: "accelerometer", 16: "light"}[source], "Wrong PG19 source")
            remaining.remove(key)
    require(not remaining, f"Export includes {len(remaining)} samples absent from PG19 manifest")


def verify(root, parquet, manifest=None, baseline=None):
    actual, device = read_export(parquet, include_device=manifest is not None)
    expected = read_oracle(root, device)
    missing = expected.keys() - actual.keys()
    require(not missing, f"Missing {len(missing)} oracle samples")
    for key, sample in expected.items():
        require(actual[key] == sample, "Sensor values, timestamp, zone or accuracy changed")
    extra = actual.keys() - expected.keys()
    if manifest is None:
        require(not extra and baseline is None, "Unexpected sample IDs require the complete PG19 manifest")
    else:
        verify_manifest(manifest, device, actual)
        prior = {}
        if baseline is not None:
            prior, prior_device = read_export(baseline, include_device=True)
            require(prior_device == device and prior.keys() <= extra, "Baseline missing or overlaps this hour")
            require(all(actual[key] == sample for key, sample in prior.items()), "Baseline sample changed")
        print(f"PG19 manifest matched all {len(actual)} exported IDs, including {len(prior)} unchanged baseline "
              f"and {len(extra) - len(prior)} additional readings outside this capture.")
    words = sum(len(sample[-1]) for sample in expected.values())
    print(f"Matched {len(expected)} samples, {words} raw float32 words.")


if __name__ == "__main__":
    if len(sys.argv) not in (3, 4, 5):
        sys.exit("Usage: verify-live-sensor-hour.py CAPTURE_DIRECTORY SENSOR_EXPORT.parquet "
                 "[PG19_BURSTS.tsv [BASELINE.parquet]]")
    verify(*map(Path, sys.argv[1:]))
