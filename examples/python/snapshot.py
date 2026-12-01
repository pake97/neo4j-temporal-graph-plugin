"""Build one game's feature matrix X_t [N, F] and mask M_t [N] from timeseries.snapshot.

Requires: pip install neo4j numpy   (torch optional)
Env: NEO4J_URI (default bolt://localhost:7687), NEO4J_USER, NEO4J_PASSWORD, GAME_ID (default G003)
"""
import os

import numpy as np
from neo4j import GraphDatabase

URI = os.environ.get("NEO4J_URI", "bolt://localhost:7687")
AUTH = (os.environ.get("NEO4J_USER", "neo4j"), os.environ.get("NEO4J_PASSWORD", "password"))
GAME_ID = os.environ.get("GAME_ID", "G003")
STATISTICS = ["points", "assists", "rebounds"]  # feature order = column order of X

QUERY = """
CALL timeseries.snapshot('Player', timeseries.gameIndex($gameId), $statistics)
YIELD elementId, values, played
RETURN elementId, values, played
"""


def snapshot(driver, game_id, statistics):
    records, _, _ = driver.execute_query(QUERY, gameId=game_id, statistics=statistics)
    # Row order from the plugin is unspecified: fix one here, so row i always means the same node.
    records = sorted(records, key=lambda r: r["elementId"])
    node_ids = [r["elementId"] for r in records]
    # values may mix ints and floats (e.g. points long[], minutes double[]); the client picks the tensor dtype.
    X = np.asarray([r["values"] for r in records], dtype=np.float32).reshape(len(records), len(statistics))
    mask = np.asarray([r["played"] for r in records], dtype=bool)
    return node_ids, X, mask


def main():
    with GraphDatabase.driver(URI, auth=AUTH) as driver:
        node_ids, X, mask = snapshot(driver, GAME_ID, STATISTICS)

    N, F = len(node_ids), len(STATISTICS)
    assert X.shape == (N, F) and mask.shape == (N,)
    print(f"X shape {X.shape}, mask shape {mask.shape}, played {int(mask.sum())}/{N}")
    # X holds RAW stored values; rows with mask == False did not play and must be masked by the model, not trusted.

    try:
        import torch
    except ImportError:
        return
    X_tensor = torch.tensor(X, dtype=torch.float32)
    mask_tensor = torch.tensor(mask, dtype=torch.bool)
    print(f"torch X {tuple(X_tensor.shape)} {X_tensor.dtype}, mask {tuple(mask_tensor.shape)} {mask_tensor.dtype}")


if __name__ == "__main__":
    main()
