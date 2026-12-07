# usage: mkconf.py <root dir on target> <tickets: on|off> <port:idle[:plain],...>  -> JSON on stdout
import json, sys
root, tickets, ports = sys.argv[1], sys.argv[2], sys.argv[3]
servers = {}
for spec in ports.split(','):
    port, idle, *mode = spec.split(':')
    plain = mode == ['plain']
    s = {"listen": [f":{port}"], "protocols": ["h1", "h2c"] if plain else ["h1", "h2", "h3"],
         "routes": [{"handle": [{"handler": "file_server", "root": f"{root}/www"}]}],
         "automatic_https": {"disable": True}}
    if not plain:
        s["tls_connection_policies"] = [{}]
    if idle != '0':
        s["idle_timeout"] = idle
    servers[f"s{port}"] = s
conf = {"admin": {"disabled": True},
        "storage": {"module": "file_system", "root": f"{root}/data"},
        "logging": {"logs": {"default": {"level": "WARN"}}},
        "apps": {"http": {"servers": servers},
                 "tls": {"certificates": {"load_files": [{"certificate": f"{root}/cert.pem", "key": f"{root}/key.pem"}]},
                         "session_tickets": {"disabled": tickets == 'off'}}}}
print(json.dumps(conf, indent=1))
