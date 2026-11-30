import json
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import synthetic  # noqa: E402


def test_generator_is_deterministic_and_labelled(tmp_path):
    q1, t1, _ = synthetic.generate(20, 1200, seed=3)
    q2, t2, _ = synthetic.generate(20, 1200, seed=3)
    assert np.array_equal(q1.cols["bid"], q2.cols["bid"]) and np.array_equal(t1.cols["price"], t2.cols["price"])
    # injected corruption has the shape its label claims
    c = q1.cols
    crossed = q1.label == "crossed"
    assert crossed.any() and (c["bid"][crossed] > c["ask"][crossed]).all()
    locked = q1.label == "locked"
    assert (c["bid"][locked] == c["ask"][locked]).all()
    clean = q1.label == ""
    assert (c["bid"][clean] < c["ask"][clean]).all() and (c["bid"][clean] > 0).all()
    dup = t1.label == "burst_dup"
    assert dup.sum() > 0
    # rows are in arrival order and ids are dense
    assert (np.diff(t1.cols["arrival"]) >= 0).all()
    assert list(t1.cols["row_id"][:3]) == [1, 2, 3]
    synthetic.write(tmp_path, q1, t1, {"label": "SYNTHETIC"})
    assert json.loads((tmp_path / "manifest.json").read_text())["label"] == "SYNTHETIC"
    first = (tmp_path / "syn_trades.lp").read_text().splitlines()[0]
    assert first.startswith("syn_trades,symbol=SYN") and "np.float64" not in first
    assert synthetic.mask_of(["CROSSED", "LOCKED"]) == 24
