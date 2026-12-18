# Gtk -> Lich::WebUI compatibility shim.
#
# Loaded only when real Gtk is unavailable (for example under `--no-gtk`). It
# provides the subset of the Ruby GTK 3 API that Lich WebUI scripts use, renders
# the widget tree as Lich WebUI protocol nodes, and serves the loopback WebSocket
# endpoint announced on stdout as WARLOCK_WEBUI_URL=ws://127.0.0.1:<port>/ws.

unless defined?(Gtk)
  require 'socket'
  require 'digest/sha1'
  require 'base64'
  require 'json'
  require 'rexml/document'
  require 'thread'
  require 'monitor'

  module Gtk
    module Version
      MAJOR = 3
      MINOR = 24
      MICRO = 0
      STRING = '3.24.0'
    end

    class Settings
      attr_accessor :gtk_application_prefer_dark_theme

      def self.default
        @default ||= new
      end

      def initialize
        @props = {}
        @gtk_application_prefer_dark_theme = false
      end

      def set_property(name, value)
        @props[name.to_s] = value
      end

      def get_property(name)
        @props[name.to_s]
      end

      def method_missing(name, *args)
        key = name.to_s
        if key.end_with?('=')
          @props[key.chop] = args.first
        else
          @props[key]
        end
      end

      def respond_to_missing?(_name, _include_private = false)
        true
      end
    end

    WEBUI_CONTRACT_VERSION = 1
    WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'

    module Shim
      @state_mutex = Mutex.new
      @render_mutex = Monitor.new
      @connections = []
      @pages = {}
      @widgets = {}
      @next_cid = 0
      @queue_mutex = Mutex.new
      @queue = Queue.new
      @queue_thread = nil
      @server_started = false
      @server = nil

      class << self
        def next_cid
          @state_mutex.synchronize do
            @next_cid += 1
            "w#{@next_cid}"
          end
        end

        def register_widget(cid, widget)
          @state_mutex.synchronize { @widgets[cid] = widget }
        end

        def rename_widget(widget, old_cid, new_cid)
          @state_mutex.synchronize do
            @widgets.delete(old_cid) if old_cid && @widgets[old_cid].equal?(widget)
            @widgets[new_cid] = widget
          end
        end

        def find_widget(cid)
          @state_mutex.synchronize { @widgets[cid] }
        end

        def truthy?(value)
          return value if value == true || value == false
          return !value.nil? && value != 0 if value.is_a?(Numeric)
          return %w[true 1 yes on].include?(value.strip.downcase) if value.is_a?(String)
          !!value
        end

        def ensure_queue_thread
          @queue_mutex.synchronize do
            return if @queue_thread && @queue_thread.alive?
            @queue_thread =
              Thread.new do
                loop do
                  job = @queue.pop
                  break if job == :stop
                  block, done, result = job
                  begin
                    result[:value] = block.call
                  rescue Exception => e # rubocop:disable Lint/RescueException
                    result[:error] = e
                  ensure
                    done << true
                  end
                end
              end
            @queue_thread.abort_on_exception = false
          end
        end

        # Runs the block on a dedicated, mutex-serialized worker. Calls made from
        # inside the worker itself run inline so nested Gtk.queue calls cannot
        # deadlock waiting on their own worker.
        def queue(&block)
          return nil unless block
          ensure_queue_thread
          return block.call if Thread.current == @queue_thread
          done = Queue.new
          result = {}
          @queue << [block, done, result]
          done.pop
          raise result[:error] if result[:error]
          result[:value]
        end

        def publish_window(window)
          descriptors = nil
          @state_mutex.synchronize do
            @pages[window.address] = window
            descriptors = @pages.values.map(&:page_descriptor)
          end
          broadcast(pages_message(descriptors))
          broadcast_render(window)
        end

        def unpublish_window(window)
          descriptors = nil
          @state_mutex.synchronize do
            @pages.delete(window.address) if @pages[window.address].equal?(window)
            descriptors = @pages.values.map(&:page_descriptor)
          end
          broadcast(pages_message(descriptors))
        end

        def broadcast_render(window)
          return false unless window.published? && !window.destroyed?
          published = @state_mutex.synchronize { @pages[window.address].equal?(window) }
          return false unless published
          @render_mutex.synchronize do
            window.next_generation
            broadcast(window.render_message, page: window.address)
          end
          true
        end

        def broadcast_page_closed(window, reason)
          page = window.address
          @state_mutex.synchronize do
            @connections.each { |conn| conn[:attached].delete(page) }
          end
          broadcast({ type: 'page_closed', page: page, reason: reason.to_s })
        end

        def pages_message(descriptors)
          { type: 'pages', pages: descriptors }
        end

        def hello_message
          { type: 'hello', contract_version: WEBUI_CONTRACT_VERSION, viewer: 'warlock-webui-shim', pages: page_descriptors }
        end

        def page_descriptors
          @state_mutex.synchronize { @pages.values.map(&:page_descriptor) }
        end

        def refusal(reason, message, page: nil, cid: nil, event: nil)
          body = { type: 'refusal', reason: reason, message: message }
          body[:page] = page if page
          body[:cid] = cid if cid
          body[:event] = event if event
          body
        end

        def broadcast(message, page: nil)
          connections = @state_mutex.synchronize { @connections.dup }
          connections.each do |conn|
            if page
              attached = @state_mutex.synchronize { conn[:attached].key?(page) }
              next unless attached
            end
            send_json(conn, message)
          end
          nil
        end

        def send_json(connection, message)
          payload = message.is_a?(String) ? message : JSON.generate(message)
          send_frame(connection, 0x1, payload)
        end

        def send_frame(connection, opcode, payload)
          payload = payload.to_s.dup
          payload.force_encoding(Encoding::BINARY)
          header = [0x80 | opcode].pack('C')
          length = payload.bytesize
          if length < 126
            header << [length].pack('C')
          elsif length < 65_536
            header << [126, length].pack('Cn')
          else
            header << [127, length].pack('CQ>')
          end
          data = header + payload
          connection[:mutex].synchronize do
            socket = connection[:socket]
            return false if connection[:closed] || socket.nil? || socket.closed?
            socket.write(data)
            socket.flush
          end
          true
        rescue StandardError
          connection[:closed] = true
          false
        end

        def start_server
          @state_mutex.synchronize do
            return nil if @server_started
            @server_started = true
          end
          server = TCPServer.new('127.0.0.1', 0)
          port = server.addr[1]
          @server = server
          Thread.new(server) do |tcp|
            loop do
              socket =
                begin
                  tcp.accept
                rescue IOError, Errno::EBADF
                  break
                rescue StandardError
                  next
                end
              Thread.new(socket) { |client| serve_connection(client) }
            end
          end
          $stdout.puts("WARLOCK_WEBUI_URL=ws://127.0.0.1:#{port}/ws")
          $stdout.flush
          port
        rescue StandardError
          nil
        end

        def serve_connection(socket)
          socket.binmode if socket.respond_to?(:binmode)
          request_line = socket.gets
          return nil unless request_line
          headers = {}
          while (line = socket.gets)
            break if line == "\r\n" || line == "\n"
            key, value = line.split(':', 2)
            headers[key.strip.downcase] = value.to_s.strip if key
          end
          key = headers['sec-websocket-key']
          if key.nil? || headers['upgrade'].to_s.downcase != 'websocket' || request_line.split[0] != 'GET'
            socket.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
            return nil
          end
          accept = Base64.strict_encode64(Digest::SHA1.digest(key + WS_GUID))
          socket.write(
            "HTTP/1.1 101 Switching Protocols\r\n" \
            "Upgrade: websocket\r\n" \
            "Connection: Upgrade\r\n" \
            "Sec-WebSocket-Accept: #{accept}\r\n\r\n"
          )
          connection = { socket: socket, mutex: Mutex.new, attached: {}, closed: false }
          @state_mutex.synchronize { @connections << connection }
          send_json(connection, hello_message)
          read_loop(connection)
          nil
        rescue StandardError
          nil
        ensure
          if defined?(connection) && connection
            @state_mutex.synchronize { @connections.delete(connection) }
          end
          if defined?(socket) && socket
            begin
              socket.close unless socket.closed?
            rescue StandardError
              nil
            end
          end
        end

        def read_loop(connection)
          socket = connection[:socket]
          buffer = +''
          message_opcode = nil
          loop do
            opcode, payload, fin = read_frame(socket)
            break if opcode.nil?
            case opcode
            when 0x8
              send_frame(connection, 0x8, payload)
              break
            when 0x9
              send_frame(connection, 0xA, payload)
            when 0xA
              next
            when 0x1, 0x2
              buffer = payload.dup.force_encoding(Encoding::BINARY)
              message_opcode = opcode
              if fin
                handle_text(connection, buffer) if message_opcode == 0x1
                buffer = +''
                message_opcode = nil
              end
            when 0x0
              buffer << payload
              if fin
                handle_text(connection, buffer) if message_opcode == 0x1
                buffer = +''
                message_opcode = nil
              end
            else
              next
            end
          end
        rescue EOFError, IOError, Errno::ECONNRESET, Errno::EPIPE, Errno::EBADF
          nil
        end

        def read_exact(socket, length)
          data = +''
          data.force_encoding(Encoding::BINARY)
          while data.bytesize < length
            chunk = socket.read(length - data.bytesize)
            raise EOFError if chunk.nil? || chunk.empty?
            data << chunk
          end
          data
        end

        def read_frame(socket)
          header = read_exact(socket, 2)
          b0 = header.getbyte(0)
          b1 = header.getbyte(1)
          fin = (b0 & 0x80) != 0
          opcode = b0 & 0x0f
          masked = (b1 & 0x80) != 0
          length = b1 & 0x7f
          if length == 126
            length = read_exact(socket, 2).unpack1('n')
          elsif length == 127
            length = read_exact(socket, 8).unpack1('Q>')
          end
          mask = masked ? read_exact(socket, 4).unpack('C*') : nil
          payload = length > 0 ? read_exact(socket, length) : ''.dup.force_encoding(Encoding::BINARY)
          if mask
            bytes = payload.unpack('C*').each_with_index.map { |b, i| b ^ mask[i & 3] }
            payload = bytes.pack('C*')
          end
          [opcode, payload, fin]
        end

        def handle_text(connection, payload)
          text = payload.dup.force_encoding(Encoding::UTF_8)
          message = JSON.parse(text)
          return unless message.is_a?(Hash)
          case message['type']
          when 'attach'
            handle_attach(connection, message)
          when 'detach'
            handle_detach(connection, message)
          when 'event'
            handle_event(connection, message)
          else
            send_json(connection, refusal('unknown_type', "Unknown message type: #{message['type']}"))
          end
        rescue JSON::ParserError, EncodingError
          send_json(connection, refusal('invalid_message', 'Invalid JSON')) rescue nil
        end

        def handle_attach(connection, message)
          page = message['page'].to_s
          window = @state_mutex.synchronize { @pages[page] }
          unless window && window.published?
            send_json(connection, refusal('unknown_page', "No page #{page}", page: page))
            return
          end
          @state_mutex.synchronize { connection[:attached][page] = true }
          render = @render_mutex.synchronize { window.render_message }
          send_json(connection, render)
        end

        def handle_detach(connection, message)
          page = message['page'].to_s
          @state_mutex.synchronize { connection[:attached].delete(page) }
          nil
        end

        def handle_event(connection, message)
          page = message['page'].to_s
          window = @state_mutex.synchronize { @pages[page] }
          unless window && window.published?
            send_json(connection, refusal('unknown_page', "No page #{page}", page: page))
            return
          end
          generation = message['generation']
          current = @render_mutex.synchronize { window.generation }
          unless generation.is_a?(Integer) && generation == current
            send_json(connection, refusal('stale_generation', 'Refused: stale generation', page: page))
            return
          end
          cid = message['cid'].to_s
          event = message['event'].to_s
          widget = find_widget(cid)
          if widget.nil? || widget.root_window != window
            send_json(connection, refusal('unknown_widget', "Unknown widget #{cid}", page: page, cid: cid, event: event))
            return
          end
          handled =
            queue do
              window.suspend_notify { widget.handle_webui_event(event, message['payload'], message['submission']) }
            end
          unless handled
            send_json(connection, refusal('unsupported_event', "Unsupported event #{event}", page: page, cid: cid, event: event))
            return
          end
          broadcast_render(window)
          nil
        end
      end
    end

    class Widget
      def initialize
        @cid = Shim.next_cid
        @name = nil
        @signals = {}
        @parent = nil
        @visible = false
        @sensitive = true
        @tooltip_text = nil
        @width_request = nil
        @height_request = nil
        @extra_properties = {}
        Shim.register_widget(@cid, self)
      end

      def cid
        @cid
      end
      alias id cid

      def cid=(value)
        value = value.to_s
        return if value.empty? || value == @cid
        old = @cid
        @cid = value
        Shim.rename_widget(self, old, value)
      end
      alias id= cid=

      def name
        @name
      end

      def name=(value)
        @name = value.to_s
      end

      def parent
        @parent
      end

      def parent=(value)
        @parent = value
      end

      def root_window
        node = self
        node = node.parent while node.respond_to?(:parent) && node.parent
        node.is_a?(Window) ? node : nil
      end

      def signal_connect(signal, &block)
        return nil unless block
        key = signal.to_s
        (@signals[key] ||= []) << block
        key
      end

      def signal_connect_after(signal, &block)
        signal_connect(signal, &block)
      end

      def signal_names
        @signals.keys
      end

      def emit(signal, *args)
        (@signals[signal.to_s] || []).dup.each { |handler| call_handler(handler, args) }
        nil
      end

      def show
        set_visible(true)
      end

      def show_all
        show_recursive
        notify_tree_changed
        self
      end

      def show_recursive
        @visible = true
        each_child_widget { |child| child.show_recursive if child.respond_to?(:show_recursive) }
      end

      def hide
        set_visible(false)
      end

      def visible?
        @visible
      end

      def set_visible(value)
        @visible = Shim.truthy?(value)
        notify_tree_changed
      end

      def visible=(value)
        set_visible(value)
      end

      def destroy
        remove_from_parent
        emit('destroy')
        @signals.clear
        self
      end

      def remove_from_parent
        parent = @parent
        return unless parent
        @parent = nil
        parent.remove_child(self) if parent.respond_to?(:remove_child)
      end

      def sensitive?
        @sensitive
      end
      alias sensitive sensitive?

      def sensitive=(value)
        value = Shim.truthy?(value)
        return if value == @sensitive
        @sensitive = value
        notify_tree_changed
      end

      def tooltip_text
        @tooltip_text
      end

      def tooltip_text=(value)
        @tooltip_text = value.nil? ? nil : value.to_s
        notify_tree_changed
      end

      def set_size_request(width = -1, height = -1)
        @width_request = width.to_i if width.to_i >= 0
        @height_request = height.to_i if height.to_i >= 0
        notify_tree_changed
        nil
      end

      def width_request
        @width_request
      end

      def width_request=(value)
        @width_request = value.to_i
      end

      def height_request
        @height_request
      end

      def height_request=(value)
        @height_request = value.to_i
      end

      def store_extra_property(name, value)
        @extra_properties[name.to_s] = value
      end

      def node_type
        'column'
      end

      def node_props
        {}
      end

      def each_child_widget
        nil
      end

      def walk_subtree(&block)
        block.call(self)
        each_child_widget { |child| child.walk_subtree(&block) }
      end

      def submission_fields
        []
      end

      def to_webui_node
        props = {}
        node_props.each { |key, value| props[key.to_s] = value unless value.nil? }
        {
          cid: @cid,
          type: node_type,
          props: props,
          children: node_children,
        }
      end

      def node_children
        []
      end

      def notify_tree_changed
        window = root_window
        window.notify_tree_changed if window && window.respond_to?(:notify_tree_changed)
      end

      def handle_webui_event(event, payload, _submission)
        case event
        when 'click'
          emit('clicked')
          true
        when 'change'
          return false if signal_handlers_empty?('changed')
          emit('changed', payload)
          true
        else
          return false if signal_handlers_empty?(event)
          emit(event, payload)
          true
        end
      end

      private

      def call_handler(handler, args)
        return handler.call if args.empty?
        arity = handler.arity
        if arity == 0
          handler.call
        elsif arity > 0
          handler.call(*args.first(arity))
        else
          handler.call(*args)
        end
      end

      def signal_handlers_empty?(signal)
        (@signals[signal.to_s] || []).empty?
      end
    end

    class Container < Widget
      def initialize(*_args)
        super()
        @children = []
      end

      def children
        @children.dup
      end

      def each(&block)
        @children.each(&block)
      end

      def each_child_widget(&block)
        @children.each(&block)
      end

      def node_children
        @children.map(&:to_webui_node)
      end

      def add(child)
        return self unless child
        child.remove_from_parent if child.respond_to?(:remove_from_parent)
        child.parent = self if child.respond_to?(:parent=)
        @children << child unless @children.include?(child)
        notify_tree_changed
        self
      end

      def pack_start(child, *_args)
        add(child)
      end

      def pack_end(child, *_args)
        add(child)
      end

      def remove(child)
        remove_child(child)
        notify_tree_changed
        self
      end

      def remove_child(child)
        @children.delete(child)
        child.parent = nil if child.respond_to?(:parent=) && child.parent.equal?(self)
      end

      def destroy
        @children.dup.each(&:destroy)
        super
      end
    end

    class Box < Container
      def initialize(orientation = :vertical, *_args)
        super()
        @orientation = orientation
        @spacing = nil
      end

      def orientation
        @orientation
      end

      def orientation=(value)
        @orientation = value
        notify_tree_changed
      end

      def vertical?
        case @orientation
        when true, 1, '1', :vertical, 'vertical', 'VERTICAL', Orientation::VERTICAL
          true
        when false, 0, '0', :horizontal, 'horizontal', 'HORIZONTAL', Orientation::HORIZONTAL
          false
        else
          true
        end
      end

      def spacing
        @spacing
      end

      def spacing=(value)
        @spacing = value.to_i
        notify_tree_changed
      end

      def node_type
        vertical? ? 'column' : 'row'
      end

      def node_props
        props = {}
        props['spacing'] = @spacing if @spacing
        props
      end
    end

    module Orientation
      HORIZONTAL = 0
      VERTICAL = 1
    end

    class VBox < Box
      def initialize(*args)
        super(:vertical, *args)
      end
    end

    class HBox < Box
      def initialize(*args)
        super(:horizontal, *args)
      end
    end

    class Grid < Container
      def initialize(*_args)
        super()
      end

      def attach(*_args)
        nil
      end

      def node_type
        'column'
      end
    end

    class Table < Grid
      def initialize(*_args)
        super()
        @rows = 0
        @columns = 0
      end

      def resize(rows, columns)
        @rows = rows.to_i
        @columns = columns.to_i
        nil
      end
    end

    class Frame < Container
      def initialize(label = nil, *_args)
        super()
        @label = label.nil? ? nil : label.to_s
      end

      def label
        @label
      end

      def label=(value)
        @label = value.nil? ? nil : value.to_s
        notify_tree_changed
      end

      def node_type
        'card'
      end

      def node_props
        props = {}
        props['title'] = @label if @label && !@label.empty?
        props
      end
    end

    class ScrolledWindow < Container
      def initialize(*_args)
        super()
      end

      def node_type
        'column'
      end
    end

    class Notebook < Container
      def initialize(*_args)
        super()
      end

      def append_page(child, _tab_label = nil)
        add(child)
      end

      def node_type
        'column'
      end
    end

    class Window < Container
      def initialize(title = nil, *_args)
        super()
        @title = title.nil? ? 'Window' : title.to_s
        @generation = 0
        @published = false
        @destroyed = false
        @notify_suspended = 0
      end

      def title
        @title
      end

      def title=(value)
        @title = value.to_s
        notify_tree_changed
      end

      def set_title(value)
        self.title = value
      end

      def address
        "/#{@cid}"
      end

      def page_descriptor
        { address: address, title: @title, id: @cid }
      end

      def published?
        @published
      end

      def destroyed?
        @destroyed
      end

      def generation
        @generation
      end

      def next_generation
        @generation += 1
      end

      def suspend_notify
        @notify_suspended += 1
        yield
      ensure
        @notify_suspended -= 1
      end

      def node_type
        'column'
      end

      def node_props
        { 'title' => @title }
      end

      def show
        show_all
      end

      def show_all
        return self if @destroyed
        show_recursive
        @published = true
        Shim.publish_window(self)
        self
      end

      def notify_tree_changed
        return unless @published && !@destroyed
        return if @notify_suspended > 0
        Shim.broadcast_render(self)
      end

      def render_message
        {
          type: 'render',
          page: address,
          generation: @generation,
          tree: to_webui_node,
          bindings: collect_bindings,
          submissions: collect_submissions,
        }
      end

      def destroy
        return self if @destroyed
        @destroyed = true
        @published = false
        emit('destroy')
        emit('delete-event')
        Shim.broadcast_page_closed(self, 'destroyed')
        Shim.unpublish_window(self)
        @children.dup.each(&:destroy)
        @parent = nil
        @signals.clear
        self
      end

      private

      def collect_bindings
        map = {}
        walk_subtree do |widget|
          names = widget.signal_names
          map[widget.cid] = names unless names.empty?
        end
        map
      end

      def collect_submissions
        map = {}
        walk_subtree do |widget|
          fields = widget.submission_fields
          map[widget.cid] = fields unless fields.empty?
        end
        map
      end
    end

    class Label < Widget
      def initialize(text = nil, *_args)
        super()
        @text = text.nil? ? '' : text.to_s
      end

      def text
        @text
      end

      def text=(value)
        value = value.nil? ? '' : value.to_s
        return if value == @text
        @text = value
        notify_tree_changed
      end

      def label
        @text
      end

      def label=(value)
        self.text = value
      end

      def node_type
        'text'
      end

      def node_props
        { 'text' => @text }
      end
    end

    class Button < Widget
      def initialize(label = nil, *_args)
        super()
        @label = label.nil? ? '' : label.to_s
      end

      def label
        @label
      end

      def label=(value)
        value = value.nil? ? '' : value.to_s
        return if value == @label
        @label = value
        notify_tree_changed
      end

      def node_type
        'button'
      end

      def node_props
        props = { 'label' => @label }
        props['disabled'] = true unless sensitive?
        props
      end

      def handle_webui_event(event, payload, submission)
        if event == 'click' || event == 'clicked'
          emit('clicked')
          true
        else
          super
        end
      end
    end

    class ToggleButton < Button
      def initialize(label = nil, active = false, *_args)
        super(label)
        @active = Shim.truthy?(active)
      end

      def active
        @active
      end

      def active?
        @active
      end

      def active=(value)
        value = Shim.truthy?(value)
        return if value == @active
        @active = value
        notify_tree_changed
      end

      def node_type
        'checkbox'
      end

      def node_props
        props = { 'label' => @label, 'checked' => !!@active }
        props['disabled'] = true unless sensitive?
        props
      end

      def submission_fields
        ['checked']
      end

      def handle_webui_event(event, payload, submission)
        if event == 'change' || event == 'toggled'
          @active = payload.nil? ? !@active : Shim.truthy?(payload)
          notify_tree_changed
          emit('toggled')
          true
        else
          super
        end
      end
    end

    class CheckButton < ToggleButton
    end

    class RadioButton < ToggleButton
      def initialize(*args)
        label = args.find { |arg| arg.is_a?(String) }
        active = args.find { |arg| arg == true || arg == false }
        super(label, active || false)
      end
    end

    module TextLike
      def initialize(text = nil, *_args)
        super()
        @text = text.nil? ? '' : text.to_s
        @label = nil
      end

      def text
        @text
      end

      def text=(value)
        value = value.nil? ? '' : value.to_s
        return if value == @text
        @text = value
        notify_tree_changed
      end

      def value
        @text
      end

      def value=(value)
        self.text = value
      end

      def label
        @label
      end

      def label=(value)
        @label = value.nil? ? nil : value.to_s
        notify_tree_changed
      end

      def node_type
        'input'
      end

      def node_props
        props = { 'value' => @text }
        props['label'] = @label if @label
        props['disabled'] = true unless sensitive?
        props
      end

      def submission_fields
        ['value']
      end

      def handle_webui_event(event, payload, submission)
        if event == 'change' || event == 'submit'
          value =
            if payload.nil? && submission.is_a?(Hash)
              submission['value'] || submission['text'] || submission['name']
            else
              payload
            end
          self.text = value.nil? ? '' : value.to_s
          emit('changed')
          true
        else
          super
        end
      end
    end

    class Entry < Widget
      include TextLike
    end

    class SpinButton < Widget
      include TextLike

      def initialize(*_args)
        super(nil)
      end

      def set_value(value)
        self.value = value
      end

      def update
        nil
      end
    end

    class TextView < Widget
      include TextLike

      def buffer
        self
      end
    end

    class ComboBoxText < Widget
      def initialize(*_args)
        super()
        @items = []
        @active = -1
        @active_text = nil
      end

      def items
        @items.dup
      end

      def append_text(text)
        @items << text.to_s
        notify_tree_changed
        nil
      end

      def append(_id, text)
        @items << text.to_s
        notify_tree_changed
        nil
      end

      def remove_all
        @items.clear
        @active = -1
        @active_text = nil
        notify_tree_changed
        nil
      end

      def active
        @active
      end

      def active=(index)
        index = index.to_i
        if index >= 0 && index < @items.length
          @active = index
          @active_text = @items[index]
        else
          @active = -1
          @active_text = nil
        end
        notify_tree_changed
      end

      def active_text
        @active_text
      end

      def active_text=(text)
        text = text.nil? ? nil : text.to_s
        index = text.nil? ? nil : @items.index(text)
        if index
          @active = index
          @active_text = text
        else
          @active = -1
          @active_text = text
        end
        notify_tree_changed
      end
      alias set_active_text active_text=

      def node_type
        'input'
      end

      def node_props
        props = { 'value' => @active_text.to_s, 'options' => @items }
        props['label'] = @label if @label
        props['disabled'] = true unless sensitive?
        props
      end

      def label
        @label
      end

      def label=(value)
        @label = value.nil? ? nil : value.to_s
        notify_tree_changed
      end

      def submission_fields
        ['value']
      end

      def handle_webui_event(event, payload, submission)
        if event == 'change'
          if payload.is_a?(Integer)
            self.active = payload
          elsif !payload.nil?
            text = payload.to_s
            if @items.include?(text)
              self.active_text = text
            elsif text =~ /\A-?\d+\z/
              self.active = text.to_i
            else
              self.active_text = text
            end
          elsif submission.is_a?(Hash)
            chosen = submission['value'] || submission['text']
            self.active_text = chosen.to_s unless chosen.nil?
          end
          emit('changed')
          true
        else
          super
        end
      end
    end

    class ComboBox < ComboBoxText
      def node_type
        'text'
      end

      def node_props
        props = { 'text' => @active_text.to_s }
        props['disabled'] = true unless sensitive?
        props
      end
    end

    class TreeView < Container
      class Selection
        attr_accessor :mode
      end

      def initialize(*_args)
        super()
        @selection = Selection.new
      end

      attr_reader :selection

      def node_type
        'column'
      end

      def model
        nil
      end

      def model=(_model)
        nil
      end

      def set_model(_model)
        nil
      end

      def append_column(_column)
        nil
      end
    end

    class Builder
      BOOLEAN_PROPERTIES = %w[active sensitive visible can_focus editable wrap hexpand vexpand has_frame].freeze
      INTEGER_PROPERTIES =
        %w[width_request height_request margin margin_left margin_right margin_top margin_bottom spacing
           max_width_chars width_chars digits columns].freeze

      def initialize(*_args)
        @objects = {}
        @pending_signals = []
      end

      def objects
        @objects
      end

      def [](id)
        get_object(id)
      end

      def get_object(id)
        return nil if id.nil?
        @objects[id.to_s] || @objects[id.to_sym]
      end

      def add_from_string(xml)
        doc = REXML::Document.new(xml.to_s)
        root = doc.root
        return self unless root
        root.elements.each('object') { |element| build_object(element, nil) }
        self
      end

      def add_from_file(path)
        add_from_string(File.read(path))
      end

      def connect_signals(receiver = nil, &block)
        @pending_signals.each do |widget, signal, handler|
          callback =
            if block
              block.call(handler)
            elsif receiver && receiver.respond_to?(handler, true)
              proc { |*args| receiver.send(handler, *args) }
            end
          next unless callback
          widget.signal_connect(signal) { |*args| callback.call(*args) }
        end
        @pending_signals.clear
        self
      end

      private

      def build_object(element, parent)
        object = resolve_class(element.attributes['class']).new
        id = element.attributes['id']
        if id && object.respond_to?(:cid=)
          object.cid = id
          @objects[id] = object
        end
        element.elements.each do |child|
          case child.name
          when 'property'
            apply_property(object, child.attributes['name'], child.text.to_s)
          when 'signal'
            @pending_signals << [object, child.attributes['name'], child.attributes['handler']]
          when 'child'
            child.elements.each('object') { |nested| build_object(nested, object) }
          end
        end
        parent.add(object) if parent && parent.respond_to?(:add)
        object
      end

      def resolve_class(name)
        raise ArgumentError, 'Gtk::Builder object is missing a class' if name.nil?
        normalized = name.to_s.sub(/\AGtk(?:::|:)?/, '')
        case normalized
        when 'Window' then Window
        when 'Box' then Box
        when 'VBox' then VBox
        when 'HBox' then HBox
        when 'Grid' then Grid
        when 'Table' then Table
        when 'Frame' then Frame
        when 'ScrolledWindow' then ScrolledWindow
        when 'Notebook' then Notebook
        when 'Label' then Label
        when 'Button' then Button
        when 'ToggleButton' then ToggleButton
        when 'CheckButton' then CheckButton
        when 'RadioButton' then RadioButton
        when 'Entry' then Entry
        when 'SpinButton' then SpinButton
        when 'TextView' then TextView
        when 'ComboBox' then ComboBox
        when 'ComboBoxText' then ComboBoxText
        when 'TreeView' then TreeView
        else Container
        end
      end

      def apply_property(object, name, value)
        return if name.nil?
        name = name.to_s
        if name == 'orientation' && object.respond_to?(:orientation=)
          object.orientation = value
          return
        end
        setter = "#{name}="
        if object.respond_to?(setter)
          object.public_send(setter, coerce_property(name, value))
        elsif object.respond_to?(:store_extra_property)
          object.store_extra_property(name, value)
        end
      end

      def coerce_property(name, value)
        return Shim.truthy?(value) if BOOLEAN_PROPERTIES.include?(name)
        return value.to_i if INTEGER_PROPERTIES.include?(name)
        value
      end
    end

    @main_level = 0
    @main_quit_queue = Queue.new

    def self.queue(&block)
      Shim.queue(&block)
    end

    def self.main
      @main_level += 1
      @main_quit_queue.pop
      nil
    ensure
      @main_level -= 1 if @main_level > 0
    end

    def self.main_quit
      @main_quit_queue.push(:quit)
      nil
    end

    def self.main_level
      @main_level
    end

    def self.events_pending?
      false
    end

    def self.main_iteration
      false
    end

    def self.main_iteration_do(_blocking = false)
      false
    end

    Shim.start_server
  end

  unless defined?(GLib)
    module GLib
      module Source
        def self.remove(_id)
          true
        end
      end

      module Idle
        def self.add(&block)
          Gtk::Shim.queue(&block) if block
          1
        end
      end

      module Timeout
        def self.add(interval_ms = 0, &block)
          return nil unless block
          if interval_ms.to_i <= 1
            Gtk::Shim.queue(&block)
          else
            Thread.new do
              sleep(interval_ms.to_f / 1000.0)
              Gtk::Shim.queue(&block)
            end
          end
          1
        end
      end
    end
  end
end
