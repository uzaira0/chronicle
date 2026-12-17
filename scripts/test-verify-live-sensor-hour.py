"""Offline synthetic acceptance and negative controls for verify-live-sensor-hour.py."""
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from pathlib import Path
from runpy import run_path
from tempfile import TemporaryDirectory
import unittest
from uuid import UUID

import pyarrow as pa
import pyarrow.parquet as pq

module = run_path(str(Path(__file__).with_name("verify-live-sensor-hour.py")))
verify = module["verify"]
exported_id = module["exported_id"]


class SensorHourTest(unittest.TestCase):
    def test_round_trip(self):
        work = Path(__file__).resolve().parents[1] / ".work"
        work.mkdir(exist_ok=True)
        with TemporaryDirectory(dir=work) as tmp:
            root = Path(tmp)
            hour, live = root / "hour", root / "hour-live"
            hour.mkdir()
            live.mkdir()
            index = ["file source_id capture_seq utc_start readings value_count"]
            receipts = ["file source capture_seq settings_version decision_seq generation lineage accepted_lsn zone offset_seconds readings sha256"]
            records = ["file position queue_id expected_sample_id timestamp accuracy"]
            axes, times, names, samples = [], [], [], []
            start = datetime(2026, 1, 2, tzinfo=timezone.utc)
            device = UUID(int=555)
            bursts = ["source\tcapture_seq\treading_count"]
            for i in range(1, 123):
                light = i == 1
                name = f"{i:06d}.pb"
                stamp = (start + timedelta(seconds=max(0, i - 2) * 30)).isoformat()
                sensor = "light" if light else "accelerometer"
                wire = bytes([i])
                (hour / name).write_bytes(wire)
                bits = "3f800000" if light else "3f800000\t80000000\t40000000"
                (hour / name).with_suffix(".tsv").write_text(bits + "\t0\n")
                index.append(f"{name} {16 if light else 9} {i} {stamp} 1 {1 if light else 3}")
                receipts.append(f"{name} android_sensor_{sensor} {i} 5 2 0 12:3 00000000/000000FF UTC 0 1 {sha256(wire).hexdigest()}")
                key = exported_id(device, 16 if light else 9, i, 0)
                bursts.append(f"{16 if light else 9}\t{i}\t1")
                records.append(f"{name} 0 {UUID(int=i + 200)} {key} {stamp} 3")
                axes.append([1.] if light else [1., -0., 2.])
                times.append(stamp)
                names.append(sensor)
                samples.append(str(key))
            for path, rows in [(hour / "index.tsv", index), (live / "receipts.tsv", receipts), (live / "records.tsv", records)]:
                path.write_text("\n".join(row.replace(" ", "\t") for row in rows) + "\n")
            (live / "complete.tsv").write_text("bursts\telapsed_ns\n122\t3600000000000\n")
            export = root / "test.parquet"

            def save():
                data = dict(sample_id=samples, random_device_id=[str(device)] * len(samples), sensor_type=names, sample_timestamp=times, timezone=["UTC"] * len(samples),
                            accuracy=[3] * len(samples), values=pa.array(axes, type=pa.list_(pa.float32())))
                for i, name in enumerate("xyzw"):
                    data[name] = pa.array([a[i] if i < len(a) else None for a in axes], type=pa.float32())
                pq.write_table(pa.table(data), export)

            save()
            verify(root, export)
            manifest = root / "bursts.tsv"
            manifest.write_text("\n".join(bursts) + "\n")
            verify(root, export, manifest)
            with self.assertRaisesRegex(ValueError, "overlaps"):
                verify(root, export, manifest, export)
            axes.append([1.])
            names.append("light")
            times.append(times[0])
            samples.append(str(exported_id(device, 16, 123, 0)))
            save()
            with self.assertRaisesRegex(ValueError, "Unexpected sample IDs"):
                verify(root, export)
            with self.assertRaisesRegex(ValueError, "absent from PG19"):
                verify(root, export, manifest)
            baseline = root / "baseline.parquet"
            pq.write_table(pq.read_table(export).slice(122), baseline)
            manifest.write_text("\n".join(bursts + ["16\t123\t1"]) + "\n")
            verify(root, export, manifest, baseline)
            axes[-1][0] = 2.
            save()
            with self.assertRaisesRegex(ValueError, "Baseline sample changed"):
                verify(root, export, manifest, baseline)
            for values in (axes, names, times, samples):
                values.pop()
            axes[1][1] = 0.  # The sign bit is the only difference.
            save()
            with self.assertRaisesRegex(ValueError, "changed"):
                verify(root, export)
            axes[1][1] = -0.
            samples[-1] = samples[-2]
            save()
            with self.assertRaisesRegex(ValueError, "Duplicate exported"):
                verify(root, export)
            (live / "receipts.tsv").write_text(receipts[0] + "\n")
            with self.assertRaises(ValueError):
                verify(root, export)


if __name__ == "__main__":
    unittest.main()
