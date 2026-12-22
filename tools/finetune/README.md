# Fine-tuning MoveNet Lightning for fast hands

Stock MoveNet loses wrists that are smeared by a fast swing. These scripts continue its training on COCO people
with simulated swing blur, then write the new weights into the original `.tflite` files (same graph, size and speed). The results ship from `models/`.

Runs on a CPU: about 25 minutes of downloads and 1-2 hours of training on 4 cores, 8 GB of disk.

    pip install torch ai-edge-litert tflite numpy pillow
    mkdir -p stock data out    # put the stock movenet_lightning.tflite and movenet_lightning_int8.tflite in stock/
    # unzip COCO's annotations_trainval2017.zip into data/
    python data.py train 9000 data/train
    python data.py val 1500 data/val
    python data.py train 24000 data/more 9000   # optional: more people, 13 GB
    python train.py 9 1e-4 warm
    python train.py 60 2e-4 final data/warm.pt
    python train.py 105 2e-4 stage2 data/final.pt   # second stage: also uses data/more, adds dim and low-res pictures
    python export.py data/stage2.pt out/movenet_lightning
    python evaluate.py stock/*.tflite out/*.tflite

- `train.py`: the stock model reads the sharp photo and the new one must give the same answer on a blurred, noisy copy.
  Where the stock model is wrong, the human label is used. Checkpoints are picked on 600 people held out of training.
- `evaluate.py`: COCO val2017 people, never used for training or picking. "swing" is a second kind of blur (forearm
  rotated around the elbow) that training does not use.

MoveNet is by Google (Apache 2.0). COCO annotations are CC BY 4.0.
