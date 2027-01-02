import type {SidebarsConfig} from '@docusaurus/plugin-content-docs';

const sidebars: SidebarsConfig = {
  docsSidebar: [
    'intro',
    'getting-started',
    {
      type: 'category',
      label: 'Core Concepts',
      items: [
        'core-concepts/tcp-connection',
        'core-concepts/sending',
        'core-concepts/tcp-listener',
        'core-concepts/tls',
        'core-concepts/tls-support-matrix',
        'core-concepts/socket-options',
        'core-concepts/memory-ownership',
        'core-concepts/interceptors',
      ],
    },
    {
      type: 'category',
      label: 'QUIC',
      items: [
        'quic/intro',
        'quic/connection',
        'quic/trace-capture',
        'quic/interop-to-sim',
      ],
    },
    {
      type: 'category',
      label: 'HTTP',
      items: [
        'http/client',
        'http/server',
        'http/redirects',
        'http/urls',
        'http/http3-first',
        'http/slow-consumers',
        'http/transfer-progress',
        'http/tunnels',
        'http/okhttp',
      ],
    },
    {
      type: 'category',
      label: 'HTTP/3 & WebTransport',
      items: [
        'http3/intro',
        'http3/webtransport',
        'http3/udp-relay',
      ],
    },
    {
      type: 'category',
      label: 'Guides',
      items: [
        'guides/choosing-the-network',
        'guides/an-app-and-a-machine-at-home',
        'guides/connecting-to-untrusted-addresses',
        'guides/building-a-protocol',
        'guides/protocols-and-engines',
        'guides/udp',
        'guides/your-own-packet-link',
        'guides/files',
        'guides/testing-with-a-fake-socket',
        'guides/every-order',
        'guides/shrinking-and-multi-release-jars',
      ],
    },
    {
      type: 'category',
      label: 'Migration',
      items: [
        'migration/alpha12',
        'migration/alpha10',
        'migration/alpha09',
      ],
    },
    {
      type: 'category',
      label: 'Platforms',
      items: [
        'platforms/jvm',
        'platforms/apple',
        'platforms/linux',
        'platforms/nodejs',
      ],
    },
  ],
};

export default sidebars;
