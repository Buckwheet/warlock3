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
  require 'stringio'

  unless defined?(GdkPixbuf)
    module GdkPixbuf
      # A zero-copy stand-in for GdkPixbuf::Pixbuf: it only reads image headers
      # to discover dimensions and keeps the source path for the WebUI renderer
      # to load, instead of unpacking an RGBA pixel buffer in Ruby.
      class Pixbuf
        PNG_SIGNATURE = "\x89PNG\r\n\x1a\n".b.freeze
        SOF_MARKERS = [0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF].freeze

        attr_reader :width, :height, :path, :src
        attr_accessor :markers

        def initialize(*args, **kwargs)
          kwargs = args.pop.merge(kwargs) if args.last.is_a?(Hash)
          @width = nil
          @height = nil
          @path = nil
          @src = nil
          @markers = []

          source = args.first
          if source.nil?
            source = kwargs[:file] || kwargs[:filename] || kwargs[:path] || kwargs[:src]
          end

          if defined?(Cairo::ImageSurface) && source.is_a?(Cairo::ImageSurface)
            @width = source.width
            @height = source.height
            @src = source.src
            @path = source.src
            @markers = source.markers.dup
          elsif source.is_a?(Pixbuf)
            @width = source.width
            @height = source.height
            @path = source.path
            @src = source.src
            @markers = source.markers.dup
          elsif source.is_a?(String) && args.length >= 3 && args[1].is_a?(Integer) && args[2].is_a?(Integer)
            @width = args[1].to_i
            @height = args[2].to_i
            @src = self.class.data_uri_for(source)
            dims = self.class.data_dimensions(source)
            @width, @height = dims if dims
          elsif source.is_a?(String) && !source.empty?
            set_from_file(source)
          end
        end

        def get_width
          @width
        end

        def get_height
          @height
        end

        def set_from_file(path)
          @path = path.to_s
          @src = @path
          dims = self.class.file_dimensions(@path)
          @width, @height = dims if dims
          self
        end

        def copy
          dup
        end
        alias new_subpixbuf copy

        def scale_simple(width, height, _interpolation = nil)
          scaled = dup
          scaled.instance_variable_set(:@width, width.to_i)
          scaled.instance_variable_set(:@height, height.to_i)
          scaled.instance_variable_set(:@markers, @markers.dup)
          scaled
        end

        def scale(width, height)
          @width = width.to_i
          @height = height.to_i
          nil
        end

        def composite(_dest, _dest_x, _dest_y, _dest_width, _dest_height, _x_offset, _y_offset, _scale_x, _scale_y, _interp, _alpha)
          nil
        end

        def self.new_from_file(path)
          new(path)
        end

        def self.new_from_data(data, width = nil, height = nil)
          if data.is_a?(String) && width.is_a?(Integer) && height.is_a?(Integer)
            new(data, width, height)
          else
            new(data)
          end
        end

        def self.file_dimensions(path)
          File.open(path, 'rb') { |file| dimensions_for_io(file) }
        end

        def self.data_dimensions(bytes)
          dimensions_for_io(StringIO.new(bytes))
        end

        def self.data_uri_for(bytes)
          mime =
            if bytes.bytesize >= 8 && bytes.byteslice(0, 8) == PNG_SIGNATURE
              'image/png'
            elsif bytes.bytesize >= 2 && bytes.getbyte(0) == 0xFF && bytes.getbyte(1) == 0xD8
              'image/jpeg'
            else
              'application/octet-stream'
            end
          "data:#{mime};base64,#{Base64.strict_encode64(bytes)}"
        end

        def self.dimensions_for_io(io)
          io.seek(0)
          signature = io.read(8)
          return nil if signature.nil?

          if signature.bytesize >= 8 && signature.byteslice(0, 8) == PNG_SIGNATURE
            header = io.read(16)
            return nil if header.nil? || header.bytesize < 16
            return nil unless header.byteslice(4, 4) == 'IHDR'
            width, height = header.byteslice(8, 8).unpack('NN')
            return [width, height]
          elsif signature.bytesize >= 2 && signature.getbyte(0) == 0xFF && signature.getbyte(1) == 0xD8
            io.seek(2)
            return jpeg_dimensions(io)
          end
          nil
        end

        def self.jpeg_dimensions(io)
          loop do
            byte = io.getbyte
            return nil if byte.nil?
            next unless byte == 0xFF
            marker = io.getbyte
            marker = io.getbyte while marker == 0xFF
            return nil if marker.nil?
            next if marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)
            return nil if marker == 0xD9 || marker == 0xDA
            length_hi = io.getbyte
            length_lo = io.getbyte
            return nil if length_hi.nil? || length_lo.nil?
            length = (length_hi << 8) | length_lo
            if SOF_MARKERS.include?(marker)
              io.getbyte # sample precision
              height_hi = io.getbyte
              height_lo = io.getbyte
              width_hi = io.getbyte
              width_lo = io.getbyte
              return nil if width_lo.nil?
              return [((width_hi << 8) | width_lo), ((height_hi << 8) | height_lo)]
            end
            io.seek(length - 2, IO::SEEK_CUR)
          end
        end
      end
    end
  end

  unless defined?(Cairo)
    module Cairo
      FORMAT_ARGB32 = 0
      FORMAT_RGB24 = 1
      FORMAT_A8 = 2
      FORMAT_A1 = 3
      FORMAT_RGB16_565 = 4
      FORMAT_RGB30 = 5

      # Records vector drawing operations as compact JSON marker hashes instead
      # of allocating an RGBA surface.
      class ImageSurface
        attr_reader :width, :height, :format, :markers
        attr_accessor :src

        def initialize(*args, **kwargs)
          kwargs = args.pop.merge(kwargs) if args.last.is_a?(Hash)
          @markers = []
          @src = kwargs[:src] || kwargs[:file] || kwargs[:path]
          first = args.first
          if defined?(GdkPixbuf::Pixbuf) && first.is_a?(GdkPixbuf::Pixbuf)
            @format = FORMAT_ARGB32
            @width = first.width.to_i
            @height = first.height.to_i
            @src ||= first.path || first.src
            return
          end
          if args.length >= 3
            @format = normalize_format(args[0])
            @width = args[1].to_i
            @height = args[2].to_i
          elsif args.length == 2
            @format = normalize_format(kwargs[:format])
            @width = args[0].to_i
            @height = args[1].to_i
          else
            @format = normalize_format(kwargs[:format])
            @width = (kwargs[:width] || args[0] || 0).to_i
            @height = (kwargs[:height] || args[1] || 0).to_i
          end
          @width = kwargs[:width].to_i if kwargs[:width]
          @height = kwargs[:height].to_i if kwargs[:height]
        end

        def create_cairo_context
          Cairo::Context.new(self)
        end
        alias context create_cairo_context

        def to_pixbuf
          return nil unless defined?(GdkPixbuf::Pixbuf)
          GdkPixbuf::Pixbuf.new(self)
        end

        def flush
          nil
        end

        def destroy
          nil
        end

        private

        def normalize_format(value)
          return FORMAT_ARGB32 if value.nil?
          return value if value.is_a?(Integer)
          case value.to_s.downcase
          when 'argb32', 'format_argb32'
            FORMAT_ARGB32
          when 'rgb24', 'format_rgb24'
            FORMAT_RGB24
          when 'a8', 'format_a8'
            FORMAT_A8
          when 'a1', 'format_a1'
            FORMAT_A1
          else
            FORMAT_ARGB32
          end
        end
      end

      class Context
        attr_reader :surface, :line_width

        def initialize(surface = nil, &block)
          @surface = surface
          @source = [0.0, 0.0, 0.0, 1.0]
          @line_width = 2.0
          @path = []
          @current = nil
          @path_start = nil
          @saved = []
          @transform = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0]
          @loose_markers = []
          yield self if block_given?
        end

        def set_source_rgba(red, green, blue, alpha = 1.0)
          @source = [red.to_f, green.to_f, blue.to_f, alpha.to_f]
          nil
        end

        def set_source_rgb(red, green, blue)
          set_source_rgba(red, green, blue, 1.0)
        end

        def set_line_width(width)
          @line_width = width.to_f
          nil
        end

        def move_to(x, y)
          point = map_point(x.to_f, y.to_f)
          @current = point
          @path_start = point
          nil
        end

        def line_to(x, y)
          point = map_point(x.to_f, y.to_f)
          if @current
            @path << {
              'type' => 'line',
              'x1' => @current[0],
              'y1' => @current[1],
              'x2' => point[0],
              'y2' => point[1],
            }
          end
          @current = point
          @path_start ||= point
          nil
        end

        def close_path
          if @current && @path_start && (@current != @path_start)
            @path << {
              'type' => 'line',
              'x1' => @current[0],
              'y1' => @current[1],
              'x2' => @path_start[0],
              'y2' => @path_start[1],
            }
            @current = @path_start
          end
          nil
        end

        def rectangle(x, y, width, height)
          p1 = map_point(x.to_f, y.to_f)
          p2 = map_point(x.to_f + width.to_f, y.to_f + height.to_f)
          min_x, max_x = [p1[0], p2[0]].minmax
          min_y, max_y = [p1[1], p2[1]].minmax
          @path << {
            'type' => 'rect',
            'x' => min_x,
            'y' => min_y,
            'w' => max_x - min_x,
            'h' => max_y - min_y,
          }
          @current = [p2[0], p2[1]]
          @path_start = @current
          nil
        end

        def arc(cx, cy, radius, angle1, angle2)
          center = map_point(cx.to_f, cy.to_f)
          scale = transform_scale
          start_angle = angle1.to_f + transform_rotation
          end_angle = angle2.to_f + transform_rotation
          @path << {
            'type' => 'arc',
            'cx' => center[0],
            'cy' => center[1],
            'r' => radius.to_f * scale,
            'start' => start_angle,
            'end' => end_angle,
          }
          @current = [
            center[0] + (radius.to_f * scale * Math.cos(end_angle)),
            center[1] + (radius.to_f * scale * Math.sin(end_angle)),
          ]
          @path_start ||= @current
          nil
        end

        def new_path
          @path = []
          @current = nil
          @path_start = nil
          nil
        end

        def stroke
          emit_markers('stroke')
          clear_path
          nil
        end

        def stroke_preserve
          emit_markers('stroke')
          nil
        end

        def fill
          emit_markers('fill')
          clear_path
          nil
        end

        def fill_preserve
          emit_markers('fill')
          nil
        end

        def paint
          target = markers_target
          if @surface.respond_to?(:width) && @surface.respond_to?(:height)
            target << {
              'type' => 'rect',
              'x' => 0.0,
              'y' => 0.0,
              'w' => @surface.width.to_f,
              'h' => @surface.height.to_f,
              'fill' => @source.dup,
            }
          end
          nil
        end

        def paint_with_alpha(alpha)
          target = markers_target
          if @surface.respond_to?(:width) && @surface.respond_to?(:height)
            color = @source.dup
            color[3] = color[3].to_f * alpha.to_f
            target << {
              'type' => 'rect',
              'x' => 0.0,
              'y' => 0.0,
              'w' => @surface.width.to_f,
              'h' => @surface.height.to_f,
              'fill' => color,
            }
          end
          nil
        end

        def save
          @saved << [@source.dup, @line_width, @transform.dup]
          nil
        end

        def restore
          entry = @saved.pop
          return nil unless entry
          @source = entry[0]
          @line_width = entry[1]
          @transform = entry[2]
          nil
        end

        def translate(tx, ty)
          a, b, c, d, e, f = @transform
          @transform = [a, b, c, d, e + (a * tx.to_f) + (c * ty.to_f), f + (b * tx.to_f) + (d * ty.to_f)]
          nil
        end

        def scale(sx, sy = sx)
          a, b, c, d, e, f = @transform
          @transform = [a * sx.to_f, b * sx.to_f, c * sy.to_f, d * sy.to_f, e, f]
          nil
        end

        def rotate(angle)
          a, b, c, d, e, f = @transform
          cos = Math.cos(angle.to_f)
          sin = Math.sin(angle.to_f)
          @transform = [
            (a * cos) + (c * sin),
            (b * cos) + (d * sin),
            (-a * sin) + (c * cos),
            (-b * sin) + (d * cos),
            e,
            f,
          ]
          nil
        end

        def save_path
          @path.length
        end

        def restore_path(length)
          @path = @path.first(length.to_i)
          nil
        end

        private

        def clear_path
          @path = []
          @current = nil
          @path_start = nil
        end

        def markers_target
          return @surface.markers if @surface.respond_to?(:markers)
          @loose_markers
        end

        def map_point(x, y)
          a, b, c, d, e, f = @transform
          [(a * x) + (c * y) + e, (b * x) + (d * y) + f]
        end

        def transform_scale
          a, b, c, d, = @transform
          Math.sqrt(((a * d) - (b * c)).abs)
        end

        def transform_rotation
          a, b, = @transform
          Math.atan2(b, a)
        end

        def emit_markers(style)
          target = markers_target
          color = @source.dup
          @path.each do |element|
            marker = marker_for(element, style, color)
            target << marker if marker
          end
          target
        end

        def marker_for(element, style, color)
          if element['type'] == 'arc' && (element['end'] - element['start']).abs >= (2 * Math::PI) - 1e-6
            marker = {
              'type' => 'circle',
              'cx' => element['cx'],
              'cy' => element['cy'],
              'r' => element['r'],
            }
          else
            marker = element.dup
          end
          if style == 'stroke'
            marker['stroke'] = color
            marker['stroke_width'] = @line_width
          elsif marker['type'] == 'line'
            marker['stroke'] = color
            marker['stroke_width'] = 1.0
          else
            marker['fill'] = color
          end
          marker
        end
      end
    end
  end

  unless defined?(Gdk)
    module Gdk
      module EventMask
        POINTER_MOTION_MASK = 1 << 6
        BUTTON_PRESS_MASK = 1 << 8
        BUTTON_RELEASE_MASK = 1 << 9
        SCROLL_MASK = 1 << 21
        STRUCTURE_MASK = 1 << 5
        EXPOSURE_MASK = 1 << 1
      end

      module ModifierType
        SHIFT_MASK = 1 << 0
        CONTROL_MASK = 1 << 2
        BUTTON1_MASK = 1 << 8
        BUTTON2_MASK = 1 << 9
        BUTTON3_MASK = 1 << 10
      end

      module ScrollDirection
        UP = 0
        DOWN = 1
        LEFT = 2
        RIGHT = 3
        SMOOTH = 4
      end

      module WindowTypeHint
        NORMAL = 0
        DIALOG = 1
        UTILITY = 2
        SPLASH_SCREEN = 3
        DOCK = 4
        DESKTOP = 5
        POPUP_MENU = 6
        TOOLTIP = 7
        NOTIFICATION = 8
        COMBO = 9
        DND = 10
        TOOLBAR = 11
      end

      class Event
        attr_accessor :x, :y, :x_root, :y_root, :state, :time, :window, :type, :send_event

        def initialize(attributes = {})
          @x = 0
          @y = 0
          @x_root = 0
          @y_root = 0
          @state = 0
          @time = 0
          @window = nil
          @type = nil
          @send_event = false
          attributes.each do |key, value|
            setter = "#{key}="
            public_send(setter, value) if respond_to?(setter)
          end
        end
      end

      class EventButton < Event
        attr_accessor :button

        def initialize(*args)
          if args.first.is_a?(Hash)
            super(args.first)
          else
            super(x: args[0] || 0, y: args[1] || 0)
            self.button = args[2] || 1
          end
          @button ||= 1
        end
      end

      class EventMotion < Event
      end

      class EventScroll < Event
        attr_accessor :direction
      end

      class Screen
        def self.default
          @default ||= new
        end

        def width
          1920
        end
        alias get_width width

        def height
          1080
        end
        alias get_height height

        def resolution
          96.0
        end

        def get_monitor_scale_factor(_monitor = 0)
          1.0
        end
      end

      class Display
        def self.default
          @default ||= new
        end

        def self.open
          default
        end

        def name
          'warlock-webui-shim'
        end

        def n_monitors
          1
        end

        def primary_monitor
          nil
        end

        def default_seat
          nil
        end

        def default_screen
          Screen.default
        end
      end

      class Window
        attr_accessor :type_hint

        def initialize
          @type_hint = nil
        end

        def set_type_hint(hint)
          @type_hint = hint
          nil
        end
        alias type_hint= set_type_hint

        def method_missing(name, *args)
          if name.to_s.end_with?('=')
            args.first
          elsif args.empty?
            nil
          else
            nil
          end
        end

        def respond_to_missing?(_name, _include_private = false)
          true
        end
      end

      class Geometry
        attr_reader :x, :y, :width, :height

        def initialize(x = 0, y = 0, width = 0, height = 0)
          @x = x
          @y = y
          @width = width
          @height = height
        end
      end
    end
  end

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
            pages = nil
            @state_mutex.synchronize do
              @connections.delete(connection)
              pages = connection[:attached].keys
            end
            (pages || []).each { |page| release_page(connection, page) }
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
          release_page(connection, page)
          nil
        end

        # Drops a connection's attachment to a page and destroys its window when
        # no other active client still has that page open.
        def release_page(connection, page)
          window = nil
          @state_mutex.synchronize do
            return nil unless connection[:attached].delete(page)
            still_attached =
              @connections.any? do |conn|
                !conn.equal?(connection) && !conn[:closed] && conn[:attached].key?(page)
              end
            window = @pages[page] unless still_attached
          end
          return nil if window.nil? || window.destroyed?
          queue { window.destroy }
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
        key = normalize_signal(signal)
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
        (@signals[normalize_signal(signal)] || []).dup.each { |handler| call_handler(handler, args) }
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

      def set_sensitive(value)
        self.sensitive = value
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
          return true if handle_pointer_click(payload)
          emit('clicked')
          true
        when 'scroll'
          return true if handle_scroll_event(payload)
          false
        when 'motion'
          return true if handle_motion_event(payload)
          false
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

      def add_events(_mask)
        nil
      end

      def set_events(_mask)
        nil
      end

      def pointer_handlers_present?
        !signal_handlers_empty?('button-press-event') || !signal_handlers_empty?('button-release-event')
      end

      def handle_pointer_click(payload)
        return false unless pointer_handlers_present?
        x = 0
        y = 0
        button = 1
        if payload.is_a?(Hash)
          x = payload['x'] || payload[:x] || 0
          y = payload['y'] || payload[:y] || 0
          button = payload['button'] || payload[:button] || 1
        end
        event = Gdk::EventButton.new(x: x, y: y, button: button.to_i, x_root: x, y_root: y)
        emit('button-press-event', self, event)
        emit('button-release-event', self, event)
        true
      end

      private

      def handle_scroll_event(payload)
        return false if signal_handlers_empty?('scroll-event')
        x = 0
        y = 0
        direction = Gdk::ScrollDirection::UP
        if payload.is_a?(Hash)
          x = payload['x'] || payload[:x] || 0
          y = payload['y'] || payload[:y] || 0
          direction = payload['direction'] || payload[:direction] || direction
        end
        event = Gdk::EventScroll.new(x: x, y: y, direction: direction)
        emit('scroll-event', self, event)
        true
      end

      def handle_motion_event(payload)
        return false if signal_handlers_empty?('motion-notify-event')
        x = 0
        y = 0
        if payload.is_a?(Hash)
          x = payload['x'] || payload[:x] || 0
          y = payload['y'] || payload[:y] || 0
        end
        event = Gdk::EventMotion.new(x: x, y: y)
        emit('motion-notify-event', self, event)
        true
      end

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
        (@signals[normalize_signal(signal)] || []).empty?
      end

      def normalize_signal(signal)
        signal.to_s.tr('_', '-')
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
        @attachments = {}
      end

      def attach(child = nil, left = 0, top = 0, width = 1, height = 1)
        return self unless child
        @attachments[child] = {
          'grid_left' => left.to_i,
          'grid_top' => top.to_i,
          'grid_width' => [width.to_i, 1].max,
          'grid_height' => [height.to_i, 1].max,
        }
        add(child)
        self
      end

      def node_type
        'grid'
      end

      def to_webui_node
        node = super
        node[:children] =
          node[:children].each_with_index.map do |child_node, index|
            attachment = @attachments[@children[index]]
            next child_node unless attachment
            child_node.merge(props: (child_node[:props] || {}).merge(attachment))
          end
        node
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
        'scrolled'
      end

      def node_props
        props = {}
        props['width'] = width_request if width_request && width_request > 0
        props['height'] = height_request if height_request && height_request > 0
        props
      end
    end

    class Notebook < Container
      def initialize(*_args)
        super()
        @tab_labels = []
        @current_page = 0
      end

      def add(child)
        result = super
        @tab_labels << '' while @tab_labels.size < @children.size
        result
      end

      def append_page(child, tab_label = nil)
        add(child)
        @tab_labels[@children.size - 1] = notebook_tab_label_text(tab_label) unless @children.empty?
        notify_tree_changed
        self
      end

      def attach_tab_label(text)
        return self if @children.empty?
        @tab_labels[@children.size - 1] = text.to_s
        notify_tree_changed
        self
      end

      def page
        @current_page
      end
      alias current_page page

      def page=(value)
        set_page(value)
      end

      def set_page(value)
        index = clamp_page(value)
        return self if index == @current_page
        @current_page = index
        notify_tree_changed
        self
      end

      def remove_child(child)
        index = @children.index(child)
        super
        @tab_labels.delete_at(index) if index
      end

      def handle_webui_event(event, payload, submission)
        if event == 'select_tab'
          return true if @children.empty?
          @current_page = clamp_page(payload)
          emit('switch-page', @current_page)
          notify_tree_changed
          true
        else
          super
        end
      end

      def to_webui_node
        {
          cid: @cid,
          type: 'notebook',
          props: {
            'active_tab' => clamp_page(@current_page),
            'tab_labels' => @tab_labels.map(&:to_s),
          },
          children: @children.map(&:to_webui_node),
        }
      end

      private

      def clamp_page(value)
        return 0 if @children.empty?
        index = value.respond_to?(:to_i) ? value.to_i : value.to_s.to_i
        index.clamp(0, @children.size - 1)
      end

      def notebook_tab_label_text(tab_label)
        return '' if tab_label.nil?
        if tab_label.respond_to?(:text)
          tab_label.text.to_s
        elsif tab_label.respond_to?(:label)
          tab_label.label.to_s
        else
          tab_label.to_s
        end
      end
    end

    class Window < Container
      attr_accessor :keep_above

      def initialize(title = nil, *_args)
        super()
        @title = title.nil? ? 'Window' : title.to_s
        @generation = 0
        @published = false
        @destroyed = false
        @keep_above = false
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

      def type_hint
        @type_hint
      end

      def type_hint=(value)
        @type_hint = value
      end

      def set_type_hint(value)
        self.type_hint = value
      end

      def set_default_size(width, height)
        @width = width.to_i
        @height = height.to_i
        notify_tree_changed
        nil
      end

      def set_modal(_value)
        nil
      end

      def set_transient_for(_parent)
        nil
      end

      def set_position(_position)
        nil
      end

      def set_decorated(_value)
        nil
      end

      def set_resizable(_value)
        nil
      end

      def set_keep_above(value)
        @keep_above = !!value
        nil
      end

      def set_keep_below(_value)
        nil
      end

      def set_skip_taskbar_hint(_value)
        nil
      end

      def set_app_paintable(_value)
        nil
      end

      def set_visual(_visual)
        nil
      end

      def set_icon(_icon)
        nil
      end

      def move(_x, _y)
        nil
      end

      def present
        show
      end

      def maximize
        nil
      end

      def fullscreen
        nil
      end

      def window
        @gdk_window ||= Gdk::Window.new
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
        props = { 'title' => @title }
        props['width'] = @width if @width
        props['height'] = @height if @height
        props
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

      def handle_webui_event(event, payload, submission)
        if event == 'activate'
          emit('activate')
          true
        else
          super
        end
      end
    end

    class Adjustment
      attr_reader :lower, :upper, :step_increment, :page_increment

      def initialize(value = 0, lower = 0, upper = 0, step_increment = 1, page_increment = 10, _page_size = nil)
        @lower = lower
        @upper = upper
        @step_increment = step_increment
        @page_increment = page_increment
        @value = clamp_value(value)
      end

      def value
        @value
      end

      def value=(new_value)
        @value = clamp_value(new_value)
      end

      def to_number(candidate)
        return candidate if candidate.is_a?(Numeric)
        Float(candidate)
      rescue ArgumentError, TypeError
        nil
      end

      def clamp_value(candidate)
        numeric = to_number(candidate)
        return @value if numeric.nil?
        lower_bound = to_number(@lower)
        upper_bound = to_number(@upper)
        return numeric unless lower_bound && upper_bound
        numeric.clamp(lower_bound, upper_bound)
      end
    end

    class SpinButton < Widget
      include TextLike

      def initialize(*args)
        super(nil)
        @adjustment = nil
        self.adjustment = args.first if args.first.is_a?(Adjustment)
      end

      attr_reader :adjustment

      def adjustment=(value)
        @adjustment = value
        self.value = value.value if value.respond_to?(:value)
      end
      alias set_adjustment adjustment=

      def value=(value)
        if @adjustment
          numeric = @adjustment.to_number(value)
          if numeric
            clamped = @adjustment.clamp_value(numeric)
            @adjustment.value = clamped
            integer_like = value.is_a?(Integer) || value.to_s.match?(/\A-?\d+\z/)
            value = integer_like ? clamped.to_i : clamped
          end
        end
        self.text = value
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
        'select'
      end

      def node_props
        {
          'options' => @items.map(&:to_s),
          'active' => @active,
          'disabled' => !sensitive?,
        }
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

    class ListStore
      include Enumerable

      def initialize(*_types)
        @rows = []
      end

      def rows
        @rows.map(&:dup)
      end

      def append(*values)
        row = values.length == 1 && values.first.is_a?(Array) ? values.first.dup : values.dup
        @rows << row
        @rows.length - 1
      end

      def set_value(iter, column, value)
        row = @rows[iter.to_i] if iter.respond_to?(:to_i)
        row[column.to_i] = value if row
        nil
      end

      def get_value(iter, column)
        row = @rows[iter.to_i] if iter.respond_to?(:to_i)
        row && row[column.to_i]
      end

      def clear
        @rows.clear
        nil
      end

      def each(&block)
        return enum_for(:each) unless block
        @rows.each(&block)
        self
      end

      def [](index)
        @rows[index]
      end

      def length
        @rows.length
      end
      alias size length
    end

    class TreeViewColumn
      attr_accessor :title

      def initialize(title = nil, *_args)
        @title = title.nil? ? '' : title.to_s
      end
    end

    class TreeSelection
      attr_accessor :mode

      def initialize(tree_view = nil)
        @tree_view = tree_view
        @signals = {}
      end

      def signal_connect(signal, &block)
        return nil unless block
        key = signal.to_s.tr('_', '-')
        (@signals[key] ||= []) << block
        key
      end

      def emit(signal, *args)
        @signals[signal.to_s.tr('_', '-')].to_a.dup.each { |handler| handler.call(*args) }
        nil
      end

      def selected
        @tree_view ? @tree_view.selected_row : nil
      end

      def select_iter(iter)
        return false unless @tree_view
        @tree_view.select_row(iter.respond_to?(:to_i) ? iter.to_i : iter)
        true
      end
    end

    class TreeView < Container
      def initialize(*_args)
        super()
        @model = nil
        @columns = []
        @selected_index = -1
        @selection = TreeSelection.new(self)
      end

      attr_reader :selection
      alias get_selection selection

      def model
        @model
      end

      def model=(model)
        @model = model
        @selected_index = -1
        notify_tree_changed
        model
      end
      alias set_model model=

      def columns
        @columns.dup
      end

      def append_column(column)
        return self unless column
        @columns << column
        notify_tree_changed
        self
      end

      def selected_row
        @selected_index
      end

      def select_row(index)
        index = index.to_i
        count = @model.respond_to?(:length) ? @model.length : nil
        index = -1 if index.negative? || (count && index >= count)
        @selected_index = index
        notify_tree_changed
        @selection.emit('changed', @selected_index)
        true
      end

      def node_type
        'table'
      end

      def node_props
        {
          'columns' => @columns.map { |column| column.respond_to?(:title) ? column.title.to_s : column.to_s },
          'rows' => table_rows,
          'selected_row' => @selected_index,
        }
      end

      def handle_webui_event(event, payload, submission)
        if event == 'select_row'
          return true if payload.nil?
          select_row(payload.is_a?(Integer) ? payload : payload.to_s.to_i)
          true
        else
          super
        end
      end

      private

      def table_rows
        if @model.respond_to?(:rows)
          @model.rows.map { |row| Array(row).map(&:to_s) }
        elsif @model.respond_to?(:each)
          list = []
          @model.each { |row| list << Array(row).map(&:to_s) }
          list
        else
          []
        end
      end
    end

    class Expander < Container
      def initialize(label = nil, *_args)
        super()
        @label = label.nil? ? '' : label.to_s
        @expanded = false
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

      def expanded
        @expanded
      end

      def expanded?
        @expanded
      end

      def expanded=(value)
        value = Shim.truthy?(value)
        return if value == @expanded
        @expanded = value
        notify_tree_changed
      end

      def node_type
        'expander'
      end

      def node_props
        {
          'label' => @label,
          'expanded' => !!@expanded,
        }
      end

      def handle_webui_event(event, payload, submission)
        if event == 'toggle'
          self.expanded = payload.nil? ? !@expanded : Shim.truthy?(payload)
          emit('toggled', @expanded)
          true
        else
          super
        end
      end
    end

    module Stock
      OK = 'gtk-ok'
      CANCEL = 'gtk-cancel'
      CLOSE = 'gtk-close'
      YES = 'gtk-yes'
      NO = 'gtk-no'
      APPLY = 'gtk-apply'
      HELP = 'gtk-help'
      ADD = 'gtk-add'
      REMOVE = 'gtk-remove'
      QUIT = 'gtk-quit'
      REFRESH = 'gtk-refresh'
      GO_BACK = 'gtk-go-back'
      GO_FORWARD = 'gtk-go-forward'
      GO_UP = 'gtk-go-up'
      GO_DOWN = 'gtk-go-down'
      OPEN = 'gtk-open'
      SAVE = 'gtk-save'
      EDIT = 'gtk-edit'
      DELETE = 'gtk-delete'
      NEW = 'gtk-new'
      STOP = 'gtk-stop'
      ABOUT = 'gtk-about'
      CONNECT = 'gtk-connect'
      DISCONNECT = 'gtk-disconnect'
      EXECUTE = 'gtk-execute'
      JUMP_TO = 'gtk-jump-to'
      HOME = 'gtk-home'
      INFO = 'gtk-info'
      ZOOM_IN = 'gtk-zoom-in'
      ZOOM_OUT = 'gtk-zoom-out'
      ZOOM_FIT = 'gtk-zoom-fit'
    end

    module PolicyType
      ALWAYS = 0
      AUTOMATIC = 1
      NEVER = 2
      EXTERNAL = 3
    end

    module ResponseType
      NONE = -1
      REJECT = -2
      ACCEPT = -3
      DELETE_EVENT = -4
      OK = -5
      CANCEL = -6
      CLOSE = -7
      YES = -8
      NO = -9
      APPLY = -10
      HELP = -11
    end

    class Image < Widget
      def initialize(*args, **kwargs)
        super()
        kwargs = args.pop.merge(kwargs) if args.last.is_a?(Hash)
        @pixbuf = nil
        @surface = nil
        @src = nil
        @width = nil
        @height = nil
        source = args.first
        source = kwargs[:pixbuf] || kwargs[:surface] || kwargs[:file] || kwargs[:path] if source.nil?
        set_from_source(source) if source
      end

      def pixbuf
        @pixbuf
      end

      def pixbuf=(value)
        set_from_source(value)
      end

      def surface
        @surface
      end

      def surface=(value)
        set_from_source(value)
      end

      def set_from_pixbuf(value)
        set_from_source(value)
      end

      def set_from_surface(value)
        set_from_source(value)
      end

      def set_from_file(path)
        set_from_source(GdkPixbuf::Pixbuf.new(path))
      end

      def set(value)
        set_from_source(value)
      end

      def clear
        @pixbuf = nil
        @surface = nil
        @src = nil
        @width = nil
        @height = nil
        notify_tree_changed
        self
      end

      def markers
        if @surface && @surface.respond_to?(:markers) && !@surface.markers.empty?
          @surface.markers
        elsif @pixbuf && @pixbuf.respond_to?(:markers) && !@pixbuf.markers.empty?
          @pixbuf.markers
        else
          []
        end
      end

      def node_type
        markers.empty? ? 'image' : 'canvas'
      end

      def node_props
        props = {}
        props['src'] = @src if @src
        props['width'] = @width if @width
        props['height'] = @height if @height
        props['markers'] = markers unless markers.empty?
        props['disabled'] = true unless sensitive?
        props
      end

      private

      def set_from_source(source)
        case source
        when GdkPixbuf::Pixbuf
          @pixbuf = source
          @surface = nil
          @src = source.src || source.path
          @width = source.width
          @height = source.height
        when Cairo::ImageSurface
          @surface = source
          @pixbuf = nil
          @src = source.src
          @width = source.width
          @height = source.height
        when String
          @pixbuf = GdkPixbuf::Pixbuf.new(source)
          @surface = nil
          @src = @pixbuf.src || @pixbuf.path
          @width = @pixbuf.width
          @height = @pixbuf.height
        end
        notify_tree_changed
        self
      end
    end

    class Layout < Container
      attr_accessor :width, :height

      def initialize(*_args)
        super()
        @positions = {}
        @width = nil
        @height = nil
      end

      def positions
        @positions.dup
      end

      def put(child, x, y)
        @positions[child] = [x.to_i, y.to_i]
        add(child)
      end

      def move(child, x, y)
        @positions[child] = [x.to_i, y.to_i]
        notify_tree_changed
        nil
      end

      def set_size(width, height)
        @width = width.to_i
        @height = height.to_i
        notify_tree_changed
        nil
      end

      def visual_child
        visual = @children.select { |child| %w[image canvas].include?(child.node_type) }
        visual.length == 1 && @children.length == 1 ? visual.first : nil
      end

      def node_type
        child = visual_child
        child ? child.node_type : 'column'
      end

      def node_props
        child = visual_child
        props = child ? child.node_props.dup : {}
        props['width'] ||= @width if @width
        props['height'] ||= @height if @height
        props
      end

      def node_children
        visual_child ? [] : super
      end
    end

    class EventBox < Container
      attr_accessor :visible_window, :above_child

      def initialize(*_args)
        super()
        @visible_window = true
        @above_child = false
      end

      def set_visible_window(value)
        @visible_window = Shim.truthy?(value)
        nil
      end

      def visible_window?
        @visible_window
      end

      def set_above_child(value)
        @above_child = Shim.truthy?(value)
        nil
      end

      def above_child?
        @above_child
      end

      def visual_child
        visual = @children.select { |child| %w[image canvas].include?(child.node_type) }
        visual.length == 1 && @children.length == 1 ? visual.first : nil
      end

      def node_type
        child = visual_child
        child ? child.node_type : 'column'
      end

      def node_props
        child = visual_child
        child ? child.node_props.dup : {}
      end

      def node_children
        visual_child ? [] : super
      end

      def handle_webui_event(event, payload, submission)
        if event == 'click'
          return true if handle_pointer_click(payload)
          child = @children.first
          if child && child.respond_to?(:pointer_handlers_present?) && child.pointer_handlers_present?
            return true if child.handle_webui_event(event, payload, submission)
          end
        end
        super
      end
    end

    class Dialog < Window
      attr_reader :content_area, :action_area

      def initialize(title = nil, *_args)
        title = 'Dialog' unless title.is_a?(String)
        super(title)
        @content_area = VBox.new(:vertical, 8)
        @action_area = HBox.new(:horizontal, 6)
        add(@content_area)
        add(@action_area)
        @last_response = nil
        @default_response = nil
      end

      def add_button(label, response_id)
        button = Button.new(label)
        button.signal_connect('clicked') { respond(response_id) }
        @action_area.add(button)
        button
      end

      def add_action_widget(widget, response_id)
        widget.signal_connect('clicked') { respond(response_id) } if widget.respond_to?(:signal_connect)
        @action_area.add(widget)
        widget
      end

      def respond(response_id)
        @last_response = response_id
        emit('response', self, response_id)
        nil
      end
      alias response respond

      def run
        @last_response
      end

      def set_default_response(response_id)
        @default_response = response_id
        nil
      end

      def set_response_sensitive(_response_id, _setting)
        nil
      end
    end

    class Menu < Container
      def initialize(*_args)
        super()
      end

      def node_type
        'menu'
      end

      def popup(*_args)
        nil
      end

      def popdown
        nil
      end

      def attach_to_widget(*_args)
        nil
      end

      def detach
        nil
      end

      def set_accel_group(_group)
        nil
      end
    end

    class MenuItem < Widget
      attr_accessor :use_underline

      def initialize(label = nil, *_args)
        super()
        @label = label.is_a?(String) ? label : ''
        @submenu = nil
        @use_underline = false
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
      alias text label
      alias text= label=

      def submenu
        @submenu
      end

      def submenu=(menu)
        @submenu = menu
        notify_tree_changed
      end

      def set_submenu(menu)
        self.submenu = menu
      end

      def node_type
        'menu_item'
      end

      def node_props
        props = { 'label' => @label }
        props['disabled'] = true unless sensitive?
        props
      end

      def node_children
        @submenu ? [@submenu.to_webui_node] : []
      end

      def handle_webui_event(event, _payload, _submission)
        if event == 'click' || event == 'activate'
          return false unless sensitive?
          emit('activate')
          true
        else
          super
        end
      end
    end

    class CheckMenuItem < MenuItem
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
      alias set_active active=

      def node_props
        props = super
        props['checked'] = !!@active
        props
      end

      def handle_webui_event(event, _payload, _submission)
        if event == 'click' || event == 'activate'
          return false unless sensitive?
          @active = !@active
          notify_tree_changed
          emit('toggled')
          emit('activate')
          true
        else
          super
        end
      end
    end

    class RadioMenuItem < CheckMenuItem
      def initialize(*args)
        label = args.find { |arg| arg.is_a?(String) }
        group = args.find { |arg| arg.is_a?(Array) || arg.is_a?(RadioMenuItem) }
        active = args.find { |arg| arg == true || arg == false }
        super(label, active || false)
        @group =
          if group.is_a?(Array)
            group.dup
          elsif group.is_a?(RadioMenuItem)
            group.group.dup
          else
            []
          end
        @group << self unless @group.include?(self)
        @active = true if @group.length == 1 && active.nil?
      end

      def group
        @group
      end

      def node_props
        props = super
        props['radio'] = true
        props
      end

      def handle_webui_event(event, _payload, _submission)
        if event == 'click' || event == 'activate'
          return false unless sensitive?
          @group.each do |item|
            next if item.equal?(self)
            item.active = false if item.respond_to?(:active=)
          end
          @active = true
          notify_tree_changed
          emit('toggled')
          emit('activate')
          true
        else
          super
        end
      end
    end

    class SeparatorMenuItem < MenuItem
      def initialize(*_args)
        super('')
      end

      def node_type
        'menu_item'
      end

      def node_props
        { 'separator' => true }
      end

      def node_children
        []
      end

      def handle_webui_event(_event, _payload, _submission)
        false
      end
    end

    class Builder
      BOOLEAN_PROPERTIES =
        %w[active sensitive visible can_focus editable wrap hexpand vexpand has_frame
           has_tooltip above_child visible_window use_underline draw_as_radio
           expanded].freeze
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
            if child.attributes['type'] == 'tab' && object.respond_to?(:attach_tab_label)
              label = nil
              child.elements.each('object') do |nested|
                built = build_object(nested, nil)
                label ||= built
              end
              object.attach_tab_label(extract_tab_label_text(label))
            else
              packing = parse_packing(child.elements['packing'])
              child.elements.each('object') do |nested|
                built = build_object(nested, object)
                apply_packing(object, built, packing)
              end
            end
          end
        end
        parent.add(object) if parent && parent.respond_to?(:add)
        object
      end

      def parse_packing(element)
        return nil unless element
        values = {}
        element.elements.each('property') do |prop|
          value = prop.text.to_i
          case prop.attributes['name'].to_s.tr('_', '-')
          when 'left-attach' then values[:left] = value
          when 'top-attach' then values[:top] = value
          when 'width' then values[:width] = value
          when 'height' then values[:height] = value
          end
        end
        values.empty? ? nil : values
      end

      def apply_packing(parent, child, packing)
        return unless packing && child && parent.respond_to?(:attach)
        parent.attach(
          child,
          packing.fetch(:left, 0),
          packing.fetch(:top, 0),
          packing.fetch(:width, 1),
          packing.fetch(:height, 1),
        )
      end

      def extract_tab_label_text(object)
        return '' if object.nil?
        return object.text.to_s if object.respond_to?(:text)
        if object.respond_to?(:each_child_widget)
          found = nil
          object.each_child_widget do |child|
            next if found
            text = extract_tab_label_text(child)
            found = text unless text.empty?
          end
          return found unless found.nil?
        end
        object.respond_to?(:label) ? object.label.to_s : ''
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
        when 'Expander' then Expander
        when 'Image' then Image
        when 'Layout' then Layout
        when 'EventBox' then EventBox
        when 'Dialog' then Dialog
        when 'Menu' then Menu
        when 'MenuItem' then MenuItem
        when 'CheckMenuItem' then CheckMenuItem
        when 'RadioMenuItem' then RadioMenuItem
        when 'SeparatorMenuItem' then SeparatorMenuItem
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
