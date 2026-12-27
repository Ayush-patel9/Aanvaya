"""Train an RCA scoring model from reviews.sql CSV output."""
import argparse
import csv
import json
from pathlib import Path

import numpy as np
import xgboost as xgb


def features(row):
    baseline = int(row["baseline"])
    release = int(row["release"])
    return [baseline, release, release - baseline, int(row["signal"] == "ERROR_SPAN")]


def portable_tree(node):
    if "leaf" in node:
        return node["leaf"]
    children = {child["nodeid"]: child for child in node["children"]}
    return {
        "feature": int(node["split"].removeprefix("f")),
        "threshold": node["split_condition"],
        "yes": portable_tree(children[node["yes"]]),
        "no": portable_tree(children[node["no"]]),
    }


def score_tree(tree, row):
    while isinstance(tree, dict):
        tree = tree["yes"] if row[tree["feature"]] < tree["threshold"] else tree["no"]
    return tree


def split_reviews(rows):
    deployments = list(dict.fromkeys(row["deployment_id"] for row in rows))
    if len(deployments) < 10:
        raise ValueError("Collect reviews from at least ten deployments before training.")
    holdout = set(deployments[-max(2, len(deployments) // 5):])
    train = [row for row in rows if row["deployment_id"] not in holdout]
    test = [row for row in rows if row["deployment_id"] in holdout]
    for group in (train, test):
        if {row["verdict"] for row in group} != {"CONFIRMED", "REJECTED"}:
            raise ValueError("Both time splits need confirmed and rejected candidates.")
    return train, test


def matrix(rows):
    return xgb.DMatrix(np.array([features(row) for row in rows], dtype=np.float32),
                       label=[row["verdict"] == "CONFIRMED" for row in rows])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reviews", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--version", required=True)
    args = parser.parse_args()
    if not args.version.strip() or len(args.version) > 100:
        parser.error("Version must be 1–100 characters.")
    with args.reviews.open(newline="") as source:
        train, test = split_reviews(list(csv.DictReader(source)))
    train_data, test_data = matrix(train), matrix(test)
    model = xgb.train({"objective": "binary:logistic", "base_score": 0.5, "max_depth": 3,
                       "eta": 0.15, "seed": 7, "nthread": 2},
                      train_data, num_boost_round=40, evals=[(test_data, "holdout")], verbose_eval=False)
    trees = [portable_tree(json.loads(tree)) for tree in model.get_dump(dump_format="json")]
    portable_margins = [sum(score_tree(tree, features(row)) for tree in trees) for row in test]
    np.testing.assert_allclose(portable_margins, model.predict(test_data, output_margin=True), atol=1e-5)
    print(model.eval(test_data, name="holdout"))
    artifact = {"schemaVersion": 1, "modelVersion": args.version, "trees": trees}
    with args.output.open("x") as destination:
        json.dump(artifact, destination, allow_nan=False)


if __name__ == "__main__":
    main()
