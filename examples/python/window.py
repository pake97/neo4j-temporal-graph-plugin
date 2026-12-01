"""Build X [N, T, F] and M [N, T] for games [start, end) from timeseries.window.

Requires: pip install neo4j numpy   (torch optional)
Env: NEO4J_URI (default bolt://localhost:7687), NEO4J_USER, NEO4J_PASSWORD, START (default 0), END (default gameCount)
"""
import os

import numpy as np
from neo4j import GraphDatabase

URI = os.environ.get("NEO4J_URI", "bolt://localhost:7687")
AUTH = (os.environ.get("NEO4J_USER", "neo4j"), os.environ.get("NEO4J_PASSWORD", "password"))
STATISTICS = ["points", "assists", "rebounds"]  # feature order = last axis of X

QUERY = """
CALL timeseries.window('Player', $start, $end, $statistics)
YIELD elementId, values, mask
RETURN elementId, values, mask
"""


def load_window(driver, start, end, statistics):
    T, F = end - start, len(statistics)
    records, _, _ = driver.execute_query(QUERY, start=start, end=end, statistics=statistics)
    # Row order from the plugin is unspecified: fix one here, so row i always means the same node.
    records = sorted(records, key=lambda r: r["elementId"])
    node_ids = [r["elementId"] for r in records]
    # values is flat and game-major: values[t * F + f]  ->  reshape(T, F). Mixed int/float -> client picks dtype.
    X = np.stack([np.asarray(r["values"], dtype=np.float32).reshape(T, F) for r in records]) \
        if records else np.zeros((0, T, F), dtype=np.float32)
    M = np.stack([np.asarray(r["mask"], dtype=bool) for r in records]) if records else np.zeros((0, T), dtype=bool)
    return node_ids, X, M


def main():
    with GraphDatabase.driver(URI, auth=AUTH) as driver:
        end = int(os.environ["END"]) if "END" in os.environ else \
            driver.execute_query("RETURN timeseries.gameCount() AS g").records[0]["g"]
        start = int(os.environ.get("START", 0))
        node_ids, X, M = load_window(driver, start, end, STATISTICS)

    N, T, F = len(node_ids), end - start, len(STATISTICS)
    assert X.shape == (N, T, F) and M.shape == (N, T)
    print(f"X shape {X.shape}, M shape {M.shape}, played {int(M.sum())}/{M.size}")
    # X holds RAW stored values; positions with M == False did not play and must be masked by the model.

    try:
        import torch
    except ImportError:
        return
    X_tensor = torch.tensor(X, dtype=torch.float32)
    M_tensor = torch.tensor(M, dtype=torch.bool)
    print(f"torch X {tuple(X_tensor.shape)} {X_tensor.dtype}, M {tuple(M_tensor.shape)} {M_tensor.dtype}")


if __name__ == "__main__":
    main()
