//! tokio's file calls as a contender of `:benchmark-file:fileCompare`; the lines it answers are described in Serve.kt.
use std::io::{BufRead, SeekFrom, Write};
use std::time::Instant;
use tokio::fs::{File, OpenOptions};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};

const GROUP: usize = 64;

struct Shape {
    what: String,
    chunk: usize,
    files: usize,
    durability: String,
    ops: usize,
}

impl Shape {
    fn parse(line: &str) -> Shape {
        let part: Vec<&str> = line.split(' ').collect();
        Shape { what: part[0].into(), chunk: part[1].parse().unwrap(), files: part[2].parse().unwrap(), durability: part[4].into(), ops: part[5].parse().unwrap() }
    }

    fn is_log(&self) -> bool {
        self.what == "Each" || self.what == "Gathered" || self.what == "Lone"
    }

    fn group(&self) -> usize {
        if self.what == "Lone" { 1 } else { GROUP }
    }

    fn name(&self, i: usize) -> String {
        if self.files == 1 { "one".into() } else { format!("of-many-{i}") }
    }

    fn place_of(&self, i: usize) -> u64 {
        let bytes: u64 = if self.files == 1 { 64 << 20 } else { 4 << 20 };
        let chunks = bytes / self.chunk as u64;
        let at = if self.what == "Random" { (i as u64 * 2_654_435_761 & 0xffff_ffff) % chunks } else { i as u64 % chunks };
        at * self.chunk as u64
    }
}

/// seek and read_exact, or seek, write_all and flush: tokio has no positioned calls.
async fn one(shape: &Shape, path: String) -> Vec<u64> {
    let writes = shape.what == "Write";
    let mut file = OpenOptions::new().read(true).write(writes).open(path).await.unwrap();
    // The largest single call a File makes; its default is 2 MiB, so a row's chunk is one call.
    let mut memory = vec![7u8; shape.chunk];
    let mut times = Vec::new();
    for i in 0..shape.ops / shape.files {
        let at = shape.place_of(i);
        let start = Instant::now();
        if file.stream_position().await.unwrap() != at {
            file.seek(SeekFrom::Start(at)).await.unwrap();
        }
        if writes {
            file.write_all(&memory).await.unwrap();
            file.flush().await.unwrap();
        } else {
            file.read_exact(&mut memory).await.unwrap();
        }
        times.push(start.elapsed().as_nanos() as u64);
    }
    times
}

async fn log(shape: &Shape, path: String) -> Vec<u64> {
    File::create(&path).await.unwrap();
    let mut file = OpenOptions::new().append(true).open(path).await.unwrap();
    let writes = if shape.what == "Each" { GROUP } else { 1 };
    let memory = vec![7u8; shape.chunk * shape.group() / writes];
    let mut times = Vec::new();
    for _ in 0..shape.ops {
        let start = Instant::now();
        for _ in 0..writes {
            file.write_all(&memory).await.unwrap();
            file.flush().await.unwrap();
        }
        match shape.durability.as_str() {
            "Ordered" => file.sync_data().await.unwrap(),
            "Flushed" => file.sync_all().await.unwrap(),
            _ => {}
        }
        times.push(start.elapsed().as_nanos() as u64);
    }
    times
}

extern "C" {
    fn clock() -> std::ffi::c_long;
}

/// The process's CPU time in ns: CLOCKS_PER_SEC is a million on Linux and macOS.
fn cpu_ns() -> u64 {
    unsafe { clock() as u64 * 1000 }
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let dir = std::env::args().nth(1).unwrap();
    println!("READY");
    for line in std::io::stdin().lock().lines() {
        let line = line.unwrap();
        let mut part = line.splitn(3, ' ');
        match part.next().unwrap() {
            "end" => return,
            "list" => println!("{}", if line.contains("Socket") { "LIST" } else { "LIST tokio" }),
            "count" => println!("COUNT 0 unknown"),
            "run" => {
                part.next();
                let shape = std::sync::Arc::new(Shape::parse(part.next().unwrap()));
                let cpu = cpu_ns();
                let start = Instant::now();
                let mut times = Vec::new();
                if shape.is_log() {
                    times = log(&shape, format!("{dir}/log-tokio")).await;
                } else {
                    let mut running = Vec::new();
                    for i in 0..shape.files {
                        let (shape, path) = (shape.clone(), format!("{dir}/{}", shape.name(i)));
                        running.push(tokio::spawn(async move { one(&shape, path).await }));
                    }
                    for one in running {
                        times.extend(one.await.unwrap());
                    }
                }
                let wall = start.elapsed().as_nanos();
                let cpu = cpu_ns() - cpu;
                times.sort_unstable();
                println!("DONE {wall} {cpu} {} {}", times[times.len() / 2], times[times.len() * 99 / 100]);
            }
            other => panic!("not a command: {other}"),
        }
        std::io::stdout().flush().unwrap();
    }
}
