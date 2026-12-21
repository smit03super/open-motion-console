"""Loads each MoveNet model, runs it on a grey frame and checks the output, so CI never ships a model
the app cannot use. Prints input/output types (the app handles uint8, int8 and float32).
A broken float16 model fails the build; a broken int8 model is optional and is removed instead,
so the app uses float16 on the CPU."""
import os
import sys

import numpy as np
from ai_edge_litert.interpreter import Interpreter

failed = False
for path in sys.argv[1:]:
    try:
        it = Interpreter(model_path=path)
        it.allocate_tensors()
        inp = it.get_input_details()[0]
        out = it.get_output_details()[0]
        dtype = inp["dtype"]
        frame = np.full(inp["shape"], 64, dtype=np.float32)
        if dtype == np.int8:
            frame = frame - 128
        it.set_tensor(inp["index"], frame.astype(dtype))
        it.invoke()
        raw = it.get_tensor(out["index"]).astype(np.float32)
        scale, zero = out.get("quantization", (0.0, 0))
        if out["dtype"] != np.float32 and scale:
            raw = (raw - zero) * scale
        ok = raw.size == 51 and np.all(np.isfinite(raw)) and raw.min() >= -0.01 and raw.max() <= 1.01
        print(f"{path}: input {inp['shape'].tolist()} {np.dtype(dtype).name}, "
              f"output {out['shape'].tolist()} {np.dtype(out['dtype']).name} -> {'ok' if ok else 'BAD'}")
        if not ok:
            raise ValueError("output out of range")
    except Exception as e:  # noqa: BLE001 - report every model, then decide
        if "_int8" in os.path.basename(path):
            print(f"::warning::{path} unusable ({e}); removed, the app will use float16")
            os.remove(path)
        else:
            print(f"::error::{path} unusable: {e}")
            failed = True
sys.exit(1 if failed else 0)
